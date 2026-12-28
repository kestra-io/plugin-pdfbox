package io.kestra.plugin.pdfbox.document;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.multipdf.Splitter;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// PDFBox saves every object it can reach, so a part drops each entry that leads back to the source document.
final class PartExtractor {
    private final PDDocument source;
    private final List<PDPage> sourcePages = new ArrayList<>();
    private final Set<COSBase> sourceObjects = identitySet();

    PartExtractor(PDDocument source) {
        this.source = source;
        var catalog = source.getDocumentCatalog().getCOSObject();
        sourceObjects.add(catalog);
        addTree(catalog.getCOSDictionary(COSName.STRUCT_TREE_ROOT), COSName.K);
        var form = catalog.getCOSDictionary(COSName.ACRO_FORM);
        if (form != null) {
            addTree(form.getDictionaryObject(COSName.FIELDS), COSName.KIDS);
        }
        // The parts are written untagged: the structure tree spans the whole source document.
        source.getDocumentCatalog().setStructureTreeRoot(null);
        for (var page : source.getPages()) {
            sourcePages.add(page);
            sourceObjects.add(page.getCOSObject());
            addTree(page.getCOSObject().getDictionaryObject(COSName.ANNOTS), COSName.KIDS);
        }
        // Splitter skips pages it cannot read, which would shift the ranges and put the wrong pages in a part.
        if (sourcePages.size() != source.getNumberOfPages()) {
            throw new IllegalArgumentException(
                "The PDF declares %d page(s) but only %d can be read; its page tree is damaged, repair the file before splitting it."
                    .formatted(source.getNumberOfPages(), sourcePages.size())
            );
        }
    }

    // One Splitter per part, because a single split keeps every part open at once.
    PDDocument extract(int start, int end) throws IOException {
        var splitter = new Splitter();
        splitter.setStartPage(start);
        splitter.setEndPage(end);
        splitter.setSplitAtPage(end - start + 1);
        var part = splitter.split(source).getFirst();
        // Splitter copies the source title, author and XMP metadata, which can describe pages outside the part.
        part.setDocumentInformation(new PDDocumentInformation());
        part.getDocumentCatalog().setMetadata(null);
        part.getDocumentCatalog().setMarkInfo(null);

        var partObjects = new ArrayList<COSDictionary>();
        int index = start - 1;
        for (var page : part.getPages()) {
            partObjects.add(page.getCOSObject());
            partObjects.addAll(annotationCopies(sourcePages.get(index++), page));
        }
        new Cleaner(part, partObjects).clean();
        return part;
    }

    // Splitter redirects links and popups to the copies, but not replies.
    private static Collection<COSDictionary> annotationCopies(PDPage sourcePage, PDPage page) throws IOException {
        var originals = sourcePage.getAnnotations();
        var annotations = page.getAnnotations();
        var copies = new IdentityHashMap<COSDictionary, COSDictionary>();
        for (int i = 0; i < annotations.size(); i++) {
            copies.put(originals.get(i).getCOSObject(), annotations.get(i).getCOSObject());
        }
        for (var copy : copies.values()) {
            // A null value removes the entry, for a reply whose comment is not on the page.
            copy.setItem(COSName.IRT, copies.get(copy.getCOSDictionary(COSName.IRT)));
        }
        return copies.values();
    }

    private void addTree(COSBase root, COSName kids) {
        var pending = new ArrayDeque<COSBase>();
        push(root, pending);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            if (node instanceof COSArray array) {
                array.forEach(item -> push(item, pending));
            } else if (node instanceof COSDictionary dictionary && sourceObjects.add(dictionary)) {
                push(dictionary.getItem(kids), pending);
            }
        }
    }

    private static void push(COSBase value, Collection<COSBase> pending) {
        var object = resolve(value);
        if (object != null) {
            pending.add(object);
        }
    }

    private static COSBase resolve(COSBase value) {
        return value instanceof COSObject reference ? reference.getObject() : value;
    }

    private static Set<COSBase> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    // Cleans the pages and annotations of one part. Source objects are copied before a change, because later parts need them.
    private final class Cleaner {
        private final PDDocument part;
        private final List<COSDictionary> partObjects;
        private final Set<COSBase> safe = identitySet();
        private final Map<COSBase, COSBase> copies = new IdentityHashMap<>();

        private Cleaner(PDDocument part, List<COSDictionary> partObjects) {
            this.part = part;
            this.partObjects = partObjects;
            safe.addAll(partObjects);
            partObjects.forEach(object -> copies.put(object, object));
        }

        private void clean() throws IOException {
            for (var page : part.getPages()) {
                var dictionary = page.getCOSObject();
                var resources = dictionary.getCOSDictionary(COSName.RESOURCES);
                if (resources != null) {
                    dictionary.setItem(COSName.RESOURCES, copyUsedResources(resources, namesUsedBy(page, resources)));
                }
            }
            for (var object : partObjects) {
                for (var key : List.copyOf(object.keySet())) {
                    var value = object.getItem(key);
                    if (COSName.AP.equals(key)) {
                        object.setItem(key, copy(value));
                    } else if (!COSName.RESOURCES.equals(key) && leadsToSource(value)) {
                        object.removeItem(key);
                    }
                }
            }
        }

        // Everything visited without meeting a source object is added to `safe`, so shared objects are walked once per part.
        private boolean leadsToSource(COSBase start) {
            var visited = identitySet();
            var pending = new ArrayDeque<COSBase>();
            push(start, pending);
            while (!pending.isEmpty()) {
                var value = pending.pop();
                if (sourceObjects.contains(value)) {
                    return true;
                }
                if (safe.contains(value) || !visited.add(value)) {
                    continue;
                }
                if (value instanceof COSDictionary dictionary) {
                    dictionary.getValues().forEach(item -> push(item, pending));
                } else if (value instanceof COSArray array) {
                    array.forEach(item -> push(item, pending));
                }
            }
            safe.addAll(visited);
            return false;
        }

        // Copies what a page draws: references to the source are cut, and each resource list keeps only what is used from it.
        private COSBase copy(COSBase value) throws IOException {
            var original = resolve(value);
            if (sourceObjects.contains(original)) {
                return null;
            }
            if (copies.containsKey(original)) {
                return copies.get(original);
            }
            if (original instanceof COSArray array) {
                var copy = new COSArray();
                copies.put(array, copy);
                for (var item : array) {
                    copy.add(copy(item));
                }
                copy.setDirect(array.isDirect());
                return copy;
            }
            if (!(original instanceof COSDictionary dictionary)) {
                return original;
            }
            // Images and embedded fonts are shared with the source instead of loading their data into every part.
            if (dictionary instanceof COSStream && !dictionary.containsKey(COSName.RESOURCES) && !leadsToSource(dictionary)) {
                return dictionary;
            }
            var copy = dictionary instanceof COSStream stream ? copyData(stream) : new COSDictionary();
            copies.put(dictionary, copy);
            var resources = dictionary.getCOSDictionary(COSName.RESOURCES);
            for (var key : dictionary.keySet()) {
                if (resources != null && COSName.RESOURCES.equals(key)) {
                    copy.setItem(key, copyUsedResources(resources, namesUsedBy(dictionary, resources)));
                } else {
                    copy.setItem(key, copy(dictionary.getItem(key)));
                }
            }
            copy.setDirect(dictionary.isDirect());
            return copy;
        }

        private COSStream copyData(COSStream stream) throws IOException {
            var copy = part.getDocument().createCOSStream();
            try (var in = stream.createRawInputStream(); var out = copy.createRawOutputStream()) {
                in.transferTo(out);
            }
            return copy;
        }

        // Pages often share one resource dictionary that lists the images of the whole document.
        private COSDictionary copyUsedResources(COSDictionary resources, Set<COSName> used) throws IOException {
            var copy = new COSDictionary();
            for (var category : resources.keySet()) {
                if (resources.getDictionaryObject(category) instanceof COSDictionary entries) {
                    var usedEntries = new COSDictionary();
                    for (var name : entries.keySet()) {
                        // Content can use the `Default*` color spaces without naming them.
                        if (used.contains(name) || COSName.COLORSPACE.equals(category) && name.getName().startsWith("Default")) {
                            usedEntries.setItem(name, copy(entries.getItem(name)));
                        }
                    }
                    copy.setItem(category, usedEntries);
                } else {
                    copy.setItem(category, copy(resources.getItem(category)));
                }
            }
            return copy;
        }
    }

    private static Set<COSName> namesUsedBy(PDPage page, COSDictionary resources) throws IOException {
        var names = new HashSet<COSName>();
        var visited = identitySet();
        try (var in = page.getContents()) {
            names.addAll(namesIn(in));
        }
        for (var annotation : page.getAnnotations()) {
            var appearance = annotation.getNormalAppearanceStream();
            if (appearance != null && !appearance.getCOSObject().containsKey(COSName.RESOURCES)) {
                addNames(appearance.getCOSObject(), visited, names);
            }
        }
        return withBorrowedNames(names, resources, visited);
    }

    private static Set<COSName> namesUsedBy(COSDictionary owner, COSDictionary resources) throws IOException {
        var names = new HashSet<COSName>();
        var visited = identitySet();
        addNames(owner, visited, names);
        return withBorrowedNames(names, resources, visited);
    }

    // Forms, patterns, soft masks and Type 3 glyphs without their own resources use the ones of the content that draws them.
    private static Set<COSName> withBorrowedNames(Set<COSName> names, COSDictionary resources, Set<COSBase> visited) throws IOException {
        var used = new HashSet<COSName>();
        var pending = new ArrayDeque<>(names);
        while (!pending.isEmpty()) {
            var name = pending.pop();
            if (!used.add(name)) {
                continue;
            }
            for (var category : resources.keySet()) {
                var entries = resources.getCOSDictionary(category);
                var entry = entries == null ? null : entries.getCOSDictionary(name);
                if (entry != null && !entry.containsKey(COSName.RESOURCES)) {
                    addNames(entry, visited, pending);
                }
            }
        }
        return used;
    }

    private static void addNames(COSDictionary entry, Set<COSBase> visited, Collection<COSName> names) throws IOException {
        if (COSName.IMAGE.equals(entry.getCOSName(COSName.SUBTYPE)) || !visited.add(entry)) {
            return;
        }
        if (entry instanceof COSStream stream && !stream.containsKey(COSName.SHADING_TYPE)) {
            try (var in = stream.createInputStream()) {
                names.addAll(namesIn(in));
            }
        }
        var mask = entry.getCOSDictionary(COSName.SMASK);
        var group = mask == null ? null : mask.getCOSDictionary(COSName.G);
        if (group != null && !group.containsKey(COSName.RESOURCES)) {
            addNames(group, visited, names);
        }
        var glyphs = entry.getCOSDictionary(COSName.CHAR_PROCS);
        if (glyphs != null) {
            for (var name : glyphs.keySet()) {
                var glyph = glyphs.getCOSDictionary(name);
                if (glyph != null && !glyph.containsKey(COSName.RESOURCES)) {
                    addNames(glyph, visited, names);
                }
            }
        }
    }

    private static Set<COSName> namesIn(InputStream content) throws IOException {
        var names = new HashSet<COSName>();
        var parser = new PDFStreamParser(content.readAllBytes());
        for (var token = parser.parseNextToken(); token != null; token = parser.parseNextToken()) {
            if (token instanceof COSName name) {
                names.add(name);
            } else if (token instanceof Operator operator && operator.getImageParameters() != null) {
                // An inline image can name a color space of the page.
                operator.getImageParameters().getValues().stream()
                    .filter(COSName.class::isInstance)
                    .forEach(value -> names.add((COSName) value));
            }
        }
        return names;
    }
}

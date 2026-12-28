package io.kestra.plugin.pdfbox.document;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.storages.StorageInterface;
import io.kestra.plugin.pdfbox.Fixtures;
import jakarta.inject.Inject;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class SplitTest {
    private static final String SECRET = "Confidential salaries";

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    private StorageInterface storage;

    // Each constant gives page 1 a different path to the source page tree or to the data of page 3.
    enum Reference {
        LINK {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                annotate(first, link(last));
            }
        },
        COMMENT_REPLY {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                var comment = new PDAnnotationText();
                comment.setPage(first);
                var reply = new PDAnnotationText();
                reply.setPage(first);
                reply.setInReplyTo(comment);
                annotate(first, comment, reply);
            }
        },
        REPLY_TO_ANOTHER_PAGE {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                var comment = new PDAnnotationText();
                comment.setContents(SECRET);
                annotate(last, comment);
                var reply = new PDAnnotationText();
                reply.setInReplyTo(comment);
                annotate(first, reply);
            }
        },
        CHAINED_ACTION {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var action = new COSDictionary();
                action.setName(COSName.S, "URI");
                action.setString(COSName.URI, "https://kestra.io");
                action.setItem(COSName.NEXT, goTo(last));
                var link = new PDAnnotationLink();
                link.getCOSObject().setItem(COSName.A, action);
                annotate(first, link);
            }
        },
        WIDGET_ACTION {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                annotate(first, button(goTo(last)));
            }
        },
        PAGE_ACTION {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var actions = new COSDictionary();
                actions.setItem(COSName.O, goTo(last));
                first.getCOSObject().setItem(COSName.AA, actions);
            }
        },
        HIDE_ACTION {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                var field = new PDAnnotationWidget();
                field.getCOSObject().setString(COSName.V, SECRET);
                annotate(last, field);
                var hide = new COSDictionary();
                hide.setName(COSName.S, "Hide");
                hide.setItem(COSName.T, field);
                annotate(first, button(hide));
            }
        },
        RESET_PARENT_FIELD {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var field = parentField(document, last);
                var reset = new COSDictionary();
                reset.setName(COSName.S, "ResetForm");
                reset.setItem(COSName.FIELDS, array(field));
                annotate(first, button(reset));
            }
        },
        CATALOG {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                parentField(document, last);
                var signature = new COSDictionary();
                signature.setItem(COSName.getPDFName("Data"), document.getDocumentCatalog());
                var widget = new PDAnnotationWidget();
                widget.getCOSObject().setItem(COSName.V, signature);
                annotate(first, widget);
            }
        },
        TAG_DESTINATION {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var root = new COSDictionary();
                var tag = new COSDictionary();
                tag.setItem(COSName.P, root);
                var secretTag = new COSDictionary();
                secretTag.setItem(COSName.P, root);
                secretTag.setString(COSName.ACTUAL_TEXT, SECRET);
                root.setItem(COSName.K, array(tag, secretTag));
                document.getDocumentCatalog().getCOSObject().setItem(COSName.STRUCT_TREE_ROOT, root);
                var link = link(first);
                var action = goTo(first);
                action.setItem(COSName.getPDFName("SD"), array(tag));
                link.getCOSObject().removeItem(COSName.DEST);
                link.getCOSObject().setItem(COSName.A, action);
                annotate(first, link);
            }
        },
        ARTICLE_THREAD {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var information = new COSDictionary();
                information.setString(COSName.TITLE, SECRET);
                var thread = new COSDictionary();
                thread.setItem(COSName.I, information);
                var bead = new COSDictionary();
                bead.setItem(COSName.P, last);
                thread.setItem(COSName.F, bead);
                var action = new COSDictionary();
                action.setName(COSName.S, "Thread");
                action.setItem(COSName.D, thread);
                annotate(first, button(action));
            }
        },
        DOCUMENT_PART {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var metadata = new COSDictionary();
                metadata.setString(COSName.NAME, SECRET);
                var sibling = new COSDictionary();
                sibling.setItem(COSName.getPDFName("DPM"), metadata);
                sibling.setItem(COSName.getPDFName("Start"), last);
                var parent = new COSDictionary();
                parent.setItem(COSName.getPDFName("DParts"), array(sibling));
                var documentPart = new COSDictionary();
                documentPart.setItem(COSName.PARENT, parent);
                first.getCOSObject().setItem(COSName.getPDFName("DPart"), documentPart);
            }
        },
        HIDDEN_FIELD {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var hidden = new COSDictionary();
                hidden.setString(COSName.V, SECRET);
                var form = new COSDictionary();
                form.setItem(COSName.FIELDS, array(hidden));
                document.getDocumentCatalog().getCOSObject().setItem(COSName.ACRO_FORM, form);
                var submit = new COSDictionary();
                submit.setName(COSName.S, "SubmitForm");
                submit.setItem(COSName.FIELDS, array(hidden));
                annotate(first, button(submit));
            }
        },
        FORM_POINTING_TO_A_PAGE {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                var form = form(document, "q Q");
                form.getCOSObject().setItem(COSName.getPDFName("PieceInfo"), last);
                draw(document, first, form);
            }
        },
        RESOURCES_OF_ANOTHER_PAGE {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                last.getResources().put(COSName.getPDFName("Unused"), form(document, "(%s) Tj".formatted(SECRET)));
                var form = form(document, "q Q");
                form.setResources(last.getResources());
                draw(document, first, form);
            }
        },
        SHARED_RESOURCES_OF_AN_APPEARANCE {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                SHARED_RESOURCES.add(document, first, last);
                var form = form(document, "q Q");
                form.setResources(first.getResources());
                var appearance = new COSDictionary();
                appearance.setItem(COSName.N, form);
                var widget = new PDAnnotationWidget();
                widget.getCOSObject().setItem(COSName.AP, appearance);
                annotate(first, widget);
            }
        },
        SHARED_RESOURCES_OF_A_SOFT_MASK {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                SHARED_RESOURCES.add(document, first, last);
                var group = form(document, "q Q");
                group.setResources(first.getResources());
                var mask = new COSDictionary();
                mask.setItem(COSName.G, group);
                var state = new COSDictionary();
                state.setItem(COSName.SMASK, mask);
                var states = new COSDictionary();
                states.setItem(COSName.getPDFName("Masked"), state);
                first.getResources().getCOSObject().setItem(COSName.EXT_G_STATE, states);
                try (var content = new PDPageContentStream(document, first, AppendMode.APPEND, false)) {
                    content.appendRawCommands("/Masked gs\n");
                }
            }
        },
        SHARED_COLOR_SPACES {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) {
                var unused = array(COSName.INDEXED, COSName.DEVICERGB, COSInteger.ZERO, new COSString(SECRET));
                var colorSpaces = new COSDictionary();
                colorSpaces.setItem(COSName.getPDFName("Unused"), unused);
                var resources = first.getResources();
                resources.getCOSObject().setItem(COSName.COLORSPACE, colorSpaces);
                document.getPages().forEach(page -> page.setResources(resources));
            }
        },
        SHARED_RESOURCES {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                var resources = first.getResources();
                resources.put(COSName.getPDFName("Unused"), form(document, "(%s) Tj".formatted(SECRET)));
                document.getPages().forEach(page -> page.setResources(resources));
            }
        },
        SHARED_RESOURCES_OF_A_FORM {
            @Override
            void add(PDDocument document, PDPage first, PDPage last) throws Exception {
                SHARED_RESOURCES.add(document, first, last);
                var resources = first.getResources();
                var form = form(document, "q Q");
                form.setResources(resources);
                draw(document, first, form);
            }
        };

        abstract void add(PDDocument document, PDPage first, PDPage last) throws Exception;
    }

    @TestFactory
    Stream<DynamicTest> shouldWriteOnlyTheRequestedPagesIntoEachPart() {
        return Stream.of(Reference.values())
            .map(reference -> DynamicTest.dynamicTest(reference.name(), () -> assertPartsAreIsolated(reference)));
    }

    private void assertPartsAreIsolated(Reference reference) throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two", SECRET))) {
            reference.add(document, document.getPage(0), document.getPage(2));
            pdf = bytes(document);
        }
        var runContext = runContextFactory.of();

        var uris = split(runContext, pdf, "1", "1-2", "3");

        assertHoldsOnly(runContext, uris.getFirst(), 1, false);
        assertHoldsOnly(runContext, uris.get(1), 2, false);
        // The source must still be intact for the parts written after the first one.
        assertHoldsOnly(runContext, uris.get(2), 1, true);
    }

    @Test
    void shouldPointLinksToThePagesOfThePart() throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two", "three"))) {
            annotate(document.getPage(0), link(document.getPage(2)));
            pdf = bytes(document);
        }
        var runContext = runContextFactory.of();

        var uris = split(runContext, pdf, "1-3", "1");

        try (var whole = Fixtures.read(runContext, uris.getFirst());
             var first = Fixtures.read(runContext, uris.get(1))) {
            assertThat(destination(whole).retrievePageNumber(), is(2));
            assertThat(destination(first).getPage(), is(nullValue()));
        }
    }

    @Test
    void shouldKeepRepliesAttachedToTheirComment() throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two"))) {
            Reference.COMMENT_REPLY.add(document, document.getPage(0), document.getPage(1));
            pdf = bytes(document);
        }
        var runContext = runContextFactory.of();

        try (var part = Fixtures.read(runContext, split(runContext, pdf, "1").getFirst())) {
            var annotations = part.getPage(0).getCOSObject().getCOSArray(COSName.ANNOTS);
            var reply = (COSDictionary) annotations.getObject(1);
            assertThat(reply.getCOSDictionary(COSName.IRT), is(sameInstance(annotations.getObject(0))));
        }
    }

    // The outer form has no resources of its own, so it takes the inner one from the page.
    @Test
    void shouldKeepSharedResourcesUsedThroughNestedForms() throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two"))) {
            var page = document.getPage(0);
            var resources = page.getResources();
            var font = resources.getFontNames().iterator().next().getName();
            resources.put(COSName.getPDFName("Inner"), form(document, "BT /%s 12 Tf 72 500 Td (nested text) Tj ET".formatted(font)));
            resources.put(COSName.getPDFName("Outer"), form(document, "/Inner Do"));
            document.getPages().forEach(other -> other.setResources(resources));
            try (var content = new PDPageContentStream(document, page, AppendMode.APPEND, false)) {
                content.drawForm((PDFormXObject) resources.getXObject(COSName.getPDFName("Outer")));
            }
            pdf = bytes(document);
        }
        var runContext = runContextFactory.of();

        // Page 2 is written first, so page 1 also proves the shared resources are restored.
        var uris = split(runContext, pdf, "2", "1");

        try (var second = Fixtures.read(runContext, uris.getFirst());
             var first = Fixtures.read(runContext, uris.get(1))) {
            assertThat(new PDFTextStripper().getText(second), not(containsString("nested text")));
            assertThat(new PDFTextStripper().getText(first), containsString("nested text"));
        }
    }

    @Test
    void shouldKeepLinksAndInheritedAttributesWhenAPageIsSplitTwice() throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two"))) {
            var page = document.getPage(0);
            annotate(page, link(document.getPage(1)));
            var parent = page.getCOSObject().getCOSDictionary(COSName.PARENT);
            for (var key : List.of(COSName.RESOURCES, COSName.MEDIA_BOX)) {
                parent.setItem(key, page.getCOSObject().getItem(key));
                page.getCOSObject().removeItem(key);
            }
            parent.setInt(COSName.ROTATE, 90);
            pdf = bytes(document);
        }
        var runContext = runContextFactory.of();

        for (var uri : split(runContext, pdf, "1-2", "1-2")) {
            try (var part = Fixtures.read(runContext, uri)) {
                assertThat(destination(part).retrievePageNumber(), is(1));
                assertThat(part.getPage(0).getRotation(), is(90));
                assertThat(part.getPage(0).getMediaBox().getWidth(), is(PDRectangle.A4.getWidth()));
                assertThat(new PDFTextStripper().getText(part), containsString("one"));
            }
        }
    }

    @Test
    void shouldRejectADamagedPageTree() throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two", "three"))) {
            document.getPage(1).getCOSObject().setName(COSName.TYPE, "Broken");
            pdf = bytes(document);
        }

        var error = assertThrows(IllegalArgumentException.class, () -> split(runContextFactory.of(), pdf, "2"));

        assertThat(error.getMessage(), containsString("page tree is damaged"));
    }

    @Test
    void shouldNotCopyTheSourceMetadataIntoTheParts() throws Exception {
        byte[] pdf;
        try (var document = Loader.loadPDF(Fixtures.textPdf("one", "two"))) {
            document.getDocumentInformation().setTitle(SECRET);
            document.getDocumentCatalog().setMetadata(
                new PDMetadata(document, new ByteArrayInputStream(SECRET.getBytes(StandardCharsets.UTF_8)))
            );
            pdf = bytes(document);
        }
        var runContext = runContextFactory.of();

        try (var part = Fixtures.read(runContext, split(runContext, pdf, "1").getFirst())) {
            assertThat(part.getDocumentInformation().getTitle(), is(nullValue()));
            assertThat(part.getDocumentCatalog().getMetadata(), is(nullValue()));
        }
    }

    private List<URI> split(RunContext runContext, byte[] pdf, String... ranges) throws Exception {
        return Split.builder()
            .from(Property.ofValue(Fixtures.put(storage, pdf, ".pdf").toString()))
            .ranges(Property.ofValue(List.of(ranges)))
            .build()
            .run(runContext)
            .getUris();
    }

    private static void assertHoldsOnly(RunContext runContext, URI uri, int pages, boolean hasSecret) throws Exception {
        try (var part = Fixtures.read(runContext, uri)) {
            int pageObjects = 0;
            var content = new StringBuilder();
            for (var key : part.getDocument().getXrefTable().keySet()) {
                var object = part.getDocument().getObjectFromPool(key).getObject();
                if (object instanceof COSDictionary dictionary && COSName.PAGE.equals(dictionary.getCOSName(COSName.TYPE))) {
                    pageObjects++;
                }
                appendStrings(object, content);
                if (object instanceof COSStream stream) {
                    try (var in = stream.createInputStream()) {
                        content.append(new String(in.readAllBytes(), StandardCharsets.ISO_8859_1));
                    }
                }
            }
            assertThat(part.getNumberOfPages(), is(pages));
            assertThat(pageObjects, is(pages));
            assertThat(content.toString(), hasSecret ? containsString(SECRET) : not(containsString(SECRET)));
            assertThat(new PDFTextStripper().getText(part), containsString(hasSecret ? SECRET : "one"));
        }
    }

    // Indirect objects are skipped here because the caller visits each of them.
    private static void appendStrings(COSBase value, StringBuilder content) {
        if (value instanceof COSString string) {
            content.append(string.getString());
        } else if (value instanceof COSArray array) {
            array.forEach(item -> appendStrings(item, content));
        } else if (value instanceof COSDictionary dictionary) {
            dictionary.getValues().forEach(item -> appendStrings(item, content));
        }
    }

    // The value sits on the field and not on its widget, so no page lists it.
    private static COSDictionary parentField(PDDocument document, PDPage page) {
        var widget = new PDAnnotationWidget();
        var field = new COSDictionary();
        field.setString(COSName.V, SECRET);
        field.setItem(COSName.KIDS, array(widget.getCOSObject()));
        widget.getCOSObject().setItem(COSName.PARENT, field);
        annotate(page, widget);
        var form = new COSDictionary();
        form.setItem(COSName.FIELDS, array(field));
        document.getDocumentCatalog().getCOSObject().setItem(COSName.ACRO_FORM, form);
        return field;
    }

    private static PDFormXObject form(PDDocument document, String content) throws Exception {
        var form = new PDFormXObject(document);
        form.setBBox(PDRectangle.A4);
        try (var out = form.getContentStream().createOutputStream()) {
            out.write(content.getBytes(StandardCharsets.ISO_8859_1));
        }
        return form;
    }

    private static void draw(PDDocument document, PDPage page, PDFormXObject form) throws Exception {
        try (var content = new PDPageContentStream(document, page, AppendMode.APPEND, false)) {
            content.drawForm(form);
        }
    }

    private static PDAnnotationWidget button(COSDictionary action) {
        var button = new PDAnnotationWidget();
        button.getCOSObject().setItem(COSName.A, action);
        return button;
    }

    private static COSArray array(COSBase... values) {
        var array = new COSArray();
        for (var value : values) {
            array.add(value);
        }
        return array;
    }

    private static PDPageDestination destination(PDDocument document) throws Exception {
        return (PDPageDestination) ((PDAnnotationLink) document.getPage(0).getAnnotations().getFirst()).getDestination();
    }

    private static PDAnnotationLink link(PDPage target) {
        var link = new PDAnnotationLink();
        link.setDestination(destinationTo(target));
        return link;
    }

    private static COSDictionary goTo(PDPage target) {
        var action = new PDActionGoTo();
        action.setDestination(destinationTo(target));
        return action.getCOSObject();
    }

    private static PDPageDestination destinationTo(PDPage target) {
        var destination = new PDPageFitDestination();
        destination.setPage(target);
        return destination;
    }

    private static void annotate(PDPage page, PDAnnotation... annotations) {
        var array = new COSArray();
        for (var annotation : annotations) {
            annotation.setRectangle(new PDRectangle(10, 10, 50, 50));
            array.add(annotation.getCOSObject());
        }
        page.getCOSObject().setItem(COSName.ANNOTS, array);
    }

    private static byte[] bytes(PDDocument document) throws Exception {
        var out = new ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }
}

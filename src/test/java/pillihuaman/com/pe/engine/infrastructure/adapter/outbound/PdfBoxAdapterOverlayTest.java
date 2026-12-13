package pillihuaman.com.pe.engine.infrastructure.adapter.outbound;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import pillihuaman.com.pe.engine.domain.exception.BusinessLogicException;
import pillihuaman.com.pe.engine.domain.model.PdfEditableStructure;
import pillihuaman.com.pe.engine.domain.model.PdfPageContent;
import pillihuaman.com.pe.engine.domain.model.TextElement;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regresión del overlay usado por {@code PUT /private/v1/pdf/update-content}.
 *
 * <p>El payload de referencia es el que envía el editor HTML: coordenadas en px a 96 dpi sobre A4
 * (793.6998 x 1122.4998), elementos a nivel de palabra y fuentes de la familia Times.
 */
class PdfBoxAdapterOverlayTest {

    /** Mismo base64 truncado que llegó en el reporte: solo contiene el final del PDF. */
    private static final String TRUNCATED_BASE64 =
            "MTMQMwCxKxAzMbI4AeSY2fkFGMAAD50AgMNCmVuZHN0cmVhbQplbmRvYmoKc3RhcnR4cmVmCjI3MjAKJSVFT0YK";

    private static final String REAL_ELEMENT_JSON =
            """
            {
              "id": "fbaf706f-76bb-44d9-9377-5106f036fdb9",
              "text": "Secretaria",
              "type": "text",
              "x": 542.79987,
              "y": 785.84985,
              "width": 64.864,
              "height": 20.799994,
              "fontSize": 15.999996,
              "lineHeight": 18.399996,
              "fontFamily": "Times-Roman",
              "fontWeight": "normal",
              "isItalic": false,
              "resourceReference": null,
              "originalX": 542.79987,
              "originalY": 785.84985,
              "originalWidth": 64.864,
              "originalHeight": 20.799994,
              "isModified": true,
              "left": 542.79987,
              "top": 785.84985
            }
            """;

    private final PdfBoxAdapter adapter = new PdfBoxAdapter();

    @Test
    @DisplayName("fontFamily del payload llega a fontName y las coordenadas se respetan")
    void deserializaElPayloadReal() throws Exception {

        final TextElement element = new ObjectMapper().readValue(REAL_ELEMENT_JSON, TextElement.class);

        assertEquals("Times-Roman", element.fontName(), "fontFamily debe mapearse a fontName");
        assertEquals("Secretaria", element.text());
        assertEquals(542.79987f, element.left(), 0.001f);
        assertEquals(785.84985f, element.top(), 0.001f);
        assertEquals("18.399996", element.lineHeight());
    }

    @Test
    @DisplayName("El texto editado se dibuja dentro de su caja (x exacto, baseline dentro del alto)")
    void colocaElTextoDentroDeSuCaja() throws Exception {

        final TextElement element =
                new ObjectMapper().readValue(REAL_ELEMENT_JSON, TextElement.class);

        final byte[] pdf = adapter
                .redrawWithTemplate(structure(page(1, element)), a4Template())
                .block();

        assertNotNull(pdf);

        final List<TextPosition> found = positionsOf(pdf, "Secretaria");

        assertTrue(!found.isEmpty(), "El texto editado debe existir en el PDF exportado");

        final TextPosition first = found.get(found.size() - 1);

        final float expectedX = element.left() * 0.75f;
        final float boxTopPt = element.top() * 0.75f;
        final float boxBottomPt = (element.top() + element.height()) * 0.75f;

        assertEquals(expectedX, first.getXDirAdj(), 1.5f, "x debe seguir la coordenada del editor");
        assertTrue(first.getYDirAdj() >= boxTopPt - 0.5f,
                "la baseline no puede quedar por encima de la caja: " + first.getYDirAdj());
        assertTrue(first.getYDirAdj() <= boxBottomPt,
                "la baseline no puede quedar por debajo de la caja: " + first.getYDirAdj());
    }

    @Test
    @DisplayName("Caracteres tipográficos y saltos de línea no rompen la exportación")
    void toleraCaracteresTipograficos() throws Exception {

        final TextElement element = element(
                "\u201CA\u00f1o de la Esperanza\u201D \u2014 (1) N\u00b0 005\u2026\nSegunda l\u00ednea",
                39.999992f, 43.749992f, "Times-Italic", "normal", true);

        final byte[] pdf = adapter
                .redrawWithTemplate(structure(page(1, element)), a4Template())
                .block();

        final String text = extractText(pdf);

        assertTrue(text.contains("A\u00f1o de la Esperanza"), "se conservan los acentos: " + text);
        assertTrue(text.contains("N\u00b0 005"), "se conserva el grado: " + text);
        assertTrue(text.contains("\"") || text.contains("-"), "translitera comillas y guiones: " + text);
    }

    @Test
    @DisplayName("Un base64OriginalPdf truncado falla con mensaje de negocio, no con IOException")
    void rechazaBase64Truncado() {

        final byte[] truncated = Base64.getDecoder().decode(TRUNCATED_BASE64);

        final BusinessLogicException error = assertThrows(
                BusinessLogicException.class,
                () -> adapter.redrawWithTemplate(structure(page(1, element("x", 10f, 10f, "Times-Roman", "normal", false))), truncated)
                        .block());

        assertTrue(error.getMessage().contains("%PDF-"), "mensaje accionable: " + error.getMessage());
    }

    @Test
    @DisplayName("Una página fuera de rango se ignora sin romper la exportación")
    void ignoraPaginasFueraDeRango() throws Exception {

        final PdfEditableStructure structure = structure(
                page(7, element("Fantasma", 100f, 100f, "Times-Roman", "normal", false)));

        final byte[] pdf = adapter.redrawWithTemplate(structure, a4Template()).block();

        assertNotNull(pdf);

        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertEquals(1, doc.getNumberOfPages(), "el original conserva su número de páginas");
        }
        assertTrue(!extractText(pdf).contains("Fantasma"), "no se dibuja nada de la página inválida");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static PdfEditableStructure structure(PdfPageContent... pages) {
        return new PdfEditableStructure("doc-test", List.of(pages), null);
    }

    private static PdfPageContent page(int pageNumber, TextElement... elements) {
        return new PdfPageContent(
                pageNumber,
                793.6998f,
                1122.4998f,
                "px",
                0,
                List.of(elements),
                List.of(),
                null,
                false,
                0);
    }

    private static TextElement element(
            String text, float left, float top, String fontName, String fontWeight, boolean italic) {
        return new TextElement(
                "id-" + Math.abs(text.hashCode()),
                text,
                left,
                top,
                100f,
                20.799994f,
                15.999996f,
                fontName,
                fontWeight,
                italic,
                "text",
                null,
                null,
                "18.399996",
                "left",
                null);
    }

    /** PDF A4 equivalente al original del reporte. */
    private static byte[] a4Template() throws IOException {
        try (PDDocument doc = new PDDocument()) {

            final PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);

            try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN), 12f);
                stream.newLineAtOffset(36f, 800f);
                stream.showText("DOCUMENTO ORIGINAL");
                stream.endText();
            }

            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static String extractText(byte[] pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            final PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        }
    }

    private static List<TextPosition> positionsOf(byte[] pdf, String needle) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            final CapturingStripper stripper = new CapturingStripper(needle);
            stripper.setSortByPosition(true);
            stripper.getText(doc);
            return stripper.captured;
        }
    }

    private static final class CapturingStripper extends PDFTextStripper {

        private final String needle;
        private final List<TextPosition> captured = new ArrayList<>();

        private CapturingStripper(String needle) throws IOException {
            this.needle = needle;
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
            if (text != null && text.contains(needle)) {
                captured.addAll(textPositions);
            }
            super.writeString(text, textPositions);
        }
    }
}

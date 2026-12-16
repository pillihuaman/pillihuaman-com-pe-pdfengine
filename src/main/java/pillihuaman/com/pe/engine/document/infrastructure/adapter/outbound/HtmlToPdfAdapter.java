package pillihuaman.com.pe.engine.document.infrastructure.adapter.outbound;

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import pillihuaman.com.pe.engine.document.application.port.outbound.PdfRendererPort;
import pillihuaman.com.pe.engine.document.domain.exception.PdfGenerationException;
import pillihuaman.com.pe.engine.document.infrastructure.config.PdfRendererConfig;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Entities;
/**
 * Adaptador de salida que convierte HTML a PDF con OpenHTMLtoPDF (PDFBox 3).
 * Operación síncrona aislada en boundedElastic para no bloquear el Event Loop.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        name = "application.pdf.engine",
        havingValue = "openhtml",
        matchIfMissing = true)
public class HtmlToPdfAdapter implements PdfRendererPort {


    private final String baseUri;

    /** A4 en puntos (210 x 297 mm) y sin margen: el editor ya posiciona en px absolutos. */
    private static final String DEFAULT_PAGE_CSS =
            "<style>@page { size: 210mm 297mm; margin: 0; }</style>";
        public HtmlToPdfAdapter(final PdfRendererConfig.PdfRendererSettings settings) {
            final String configured = settings.baseUri();
            if (configured == null || configured.isBlank()) {
                this.baseUri = PdfRendererConfig.DEFAULT_BASE_URI;
            } else {
                // openhtmltopdf resuelve rutas relativas solo si el baseUri termina en '/'
                this.baseUri = configured.endsWith("/") ? configured : configured + "/";
            }
        }

        @Override
        public Mono<byte[]> render(final String processedHtml) {

            if (processedHtml == null || processedHtml.isBlank()) {
                return Mono.error(new PdfGenerationException("HTML content is null or empty"));
            }

            final String safeHtml = sanitizeHtmlForXmlParser(processedHtml);

            return Mono.fromCallable(() -> {
                        final ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
                        try {
                            final PdfRendererBuilder builder = new PdfRendererBuilder();
                            builder.useFastMode();
                            builder.withHtmlContent(safeHtml, baseUri);
                            builder.toStream(outputStream);
                            builder.run();
                            return outputStream.toByteArray();
                        } finally {
                            try {
                                outputStream.close();
                            } catch (Exception ignored) {
                            }
                        }
                    })
                    .onErrorMap(ex -> {
                        if (ex instanceof PdfGenerationException) {
                            return ex;
                        }
                        String errorMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                        if (ex.getClass().getName().contains("XRRuntimeException") || errorMsg.contains("SAXParseException")) {
                            return new PdfGenerationException(
                                    "Malformed XHTML. OpenHTMLtoPDF requires strict XML. Check for unclosed tags or unescaped '&'. Details: "
                                            + errorMsg,
                                    ex);
                        }
                        return new PdfGenerationException("Error rendering HTML to PDF: " + errorMsg, ex);
                    })
                    .subscribeOn(Schedulers.boundedElastic());
        }

        private String sanitizeHtmlForXmlParser(final String rawHtml) {
            String cleaned = rawHtml;

            // ── PASO 1: Correcciones de CSS (Jsoup NO las puede hacer) ─────────────────────
            cleaned = cleaned.replaceAll("(?i)<style>\\s*\\{", "<style>body {");
            cleaned = cleaned.replaceAll("@page\\s*\\(([^)]*)\\)", "@page {$1}");
            cleaned = cleaned.replaceAll("(?i)min-height\\s*:\\s*auto", "min-height: 100%");

            // ── PASO 2: Extraer todos los <style> y consolidarlos en el head ───────────────
            final StringBuilder styles = new StringBuilder();
            final Pattern stylePattern = Pattern.compile("(?is)<style[^>]*>.*?</style>");
            final Matcher matcher = stylePattern.matcher(cleaned);
            while (matcher.find()) {
                styles.append(matcher.group());
            }
            cleaned = matcher.replaceAll("");

            // ── PASO 3: Si el cliente no define @page, fijar A4 sin márgenes ───────────────
            final String lowerStyles = styles.toString().toLowerCase(Locale.ROOT);
            final String lowerCleaned = cleaned.toLowerCase(Locale.ROOT);
            if (!lowerStyles.contains("@page") && !lowerCleaned.contains("@page")) {
                styles.append(DEFAULT_PAGE_CSS);
            }

            // ── PASO 4: Asegurar estructura documento (doctype + html + head + body) ───────
            final String lower = cleaned.toLowerCase(Locale.ROOT).trim();
            if (!lower.startsWith("<!doctype") && !lower.startsWith("<html")) {
                cleaned = "<!DOCTYPE html><html><head><meta charset=\"UTF-8\"/>"
                        + styles
                        + "</head><body>"
                        + cleaned
                        + "</body></html>";
            } else {
                if (cleaned.toLowerCase(Locale.ROOT).contains("<head>")) {
                    cleaned = cleaned.replaceFirst("(?i)<head>", "<head>" + styles);
                } else {
                    cleaned = cleaned.replaceFirst("(?i)<html[^>]*>", "$0<head>" + styles + "</head>");
                }
            }

            // ── PASO 5: Jsoup → XHTML estricto (arregla <meta>, <br>, <img>, <link>, etc.) ─
            return toStrictXhtml(cleaned);
        }

        /**
         * Parsea el HTML con Jsoup (parser HTML5, tolerante) y lo serializa como XHTML
         * estricto. Jsoup cierra automáticamente los void elements ({@code <meta/>},
         * {@code <br/>}, {@code <img/>}, {@code <link/>}, {@code <input/>}, ...) y escapa
         * los {@code &} sueltos. El contenido de {@code <style>} se trata como raw text,
         * por lo que el CSS no se altera.
         */
        private String toStrictXhtml(final String html) {
            try {
                final Document doc = Jsoup.parse(html);
                doc.outputSettings()
                        .syntax(Document.OutputSettings.Syntax.xml)
                        .escapeMode(Entities.EscapeMode.xhtml)
                        .charset("UTF-8")
                        .prettyPrint(false);

                final String serialized = doc.outerHtml();
                return serialized.toLowerCase(Locale.ROOT).trim().startsWith("<!doctype")
                        ? serialized
                        : "<!DOCTYPE html>\n" + serialized;
            } catch (Exception e) {
                throw new PdfGenerationException(
                        "Failed to normalize HTML to strict XHTML: " + e.getMessage(), e);
            }
        }
    }

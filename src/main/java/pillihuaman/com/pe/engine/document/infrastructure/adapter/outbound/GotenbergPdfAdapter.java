package pillihuaman.com.pe.engine.document.infrastructure.adapter.outbound;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import pillihuaman.com.pe.engine.document.application.port.outbound.PdfRendererPort;
import pillihuaman.com.pe.engine.document.domain.exception.PdfGenerationException;
import reactor.core.publisher.Mono;

/**
 * Adaptador de salida: render HTML → PDF vía Gotenberg (Chromium headless).
 *
 * Se activa con {@code application.pdf.engine=gotenberg}.
 * Si no se especifica, permanece activo {@link HtmlToPdfAdapter} (OpenHTMLtoPDF) por compatibilidad.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        name = "application.pdf.engine",
        havingValue = "gotenberg")
public class GotenbergPdfAdapter implements PdfRendererPort {

    private static final Duration RENDER_TIMEOUT = Duration.ofSeconds(60);
    private static final int MAX_PAYLOAD_BYTES = 100 * 1024 * 1024;

    private final WebClient webClient;

    public GotenbergPdfAdapter(
            final WebClient.Builder webClientBuilder,
            @Value("${application.pdf.gotenberg.url:http://localhost:3000}") final String gotenbergUrl) {
        final String baseUrl = gotenbergUrl.endsWith("/")
                ? gotenbergUrl.substring(0, gotenbergUrl.length() - 1)
                : gotenbergUrl;
        this.webClient = webClientBuilder
                .baseUrl(baseUrl)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(MAX_PAYLOAD_BYTES))
                .build();
        log.info("GotenbergPdfAdapter initialized: baseUrl={}", baseUrl);
    }

    @Override
    public Mono<byte[]> render(final String processedHtml) {
        if (processedHtml == null || processedHtml.isBlank()) {
            return Mono.error(new PdfGenerationException("HTML content is null or empty"));
        }

        final MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("files", new ByteArrayResource(
                        processedHtml.getBytes(StandardCharsets.UTF_8)) {
                    @Override
                    public String getFilename() {
                        return "index.html";
                    }
                })
                .contentType(MediaType.TEXT_HTML);

        // Respeta @page { size: A4; margin: ... } de la plantilla
        builder.part("preferCssPageSize", "true");
        builder.part("printBackground", "true");

        // Fallback A4 si la plantilla no define @page
        builder.part("paperWidth", "8.27");
        builder.part("paperHeight", "11.7");
        builder.part("marginTop", "0");
        builder.part("marginBottom", "0");
        builder.part("marginLeft", "0");
        builder.part("marginRight", "0");

        return webClient.post()
                .uri("/forms/chromium/convert/html")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(builder.build()))
                .retrieve()
                .bodyToMono(byte[].class)
                .timeout(RENDER_TIMEOUT)
                .doOnSuccess(bytes -> log.info(
                        "Gotenberg render OK: {} bytes", bytes.length))
                .onErrorMap(ex -> {
                    if (ex instanceof PdfGenerationException) {
                        return ex;
                    }
                    final String msg = ex.getMessage() != null
                            ? ex.getMessage()
                            : ex.getClass().getSimpleName();
                    return new PdfGenerationException(
                            "Error rendering HTML to PDF via Gotenberg: " + msg, ex);
                });
    }
}
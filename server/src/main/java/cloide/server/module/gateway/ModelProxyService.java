package cloide.server.module.gateway;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.module.project.service.ProjectAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;

@Service
public class ModelProxyService {
    private static final Logger log = LoggerFactory.getLogger(ModelProxyService.class);
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private final ModelGatewayService gateways;
    private final ProjectAccess access;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public ModelProxyService(ModelGatewayService gateways, ProjectAccess access, ObjectMapper json) {
        this.gateways = gateways;
        this.access = access;
        this.json = json;
    }

    public void complete(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            byte[] raw = request.getInputStream().readNBytes(MAX_BODY + 1);
            if (raw.length > MAX_BODY) {
                writeError(response, ErrorCode.INVALID_REQUEST_PARAMETER);
                return;
            }
            ObjectNode body = parseBody(raw);
            boolean stream = body.path("stream").asBoolean(false);
            String requested = body.path("model").isMissingNode() || body.path("model").isNull()
                    ? null : body.path("model").asText();
            var session = gateways.openSession(request.getHeader("Authorization"), requested, stream,
                    access::canRun);
            body.put("model", session.lease().model());
            if (stream) {
                var opts = body.has("stream_options") && body.get("stream_options").isObject()
                        ? (ObjectNode) body.get("stream_options") : body.putObject("stream_options");
                opts.put("include_usage", true);
            }
            forward(session, body, stream, response);
        } catch (BusinessException ex) {
            writeError(response, ex.getErrorCode());
        }
    }

    private void forward(ModelGatewayService.ProxySession session, ObjectNode body, boolean stream,
            HttpServletResponse response) throws IOException {
        var policy = session.policy();
        try {
            gateways.validateEndpoint(policy.baseUrl(), policy.allowInsecureHttp());
        } catch (BusinessException ex) {
            gateways.finishCall(session.lease(), session.callId(), "failed", 0, 0, ex.getErrorCode());
            writeError(response, ex.getErrorCode());
            return;
        }
        String target = policy.baseUrl().replaceAll("/+$", "");
        if (!target.endsWith("/chat/completions")) target = target + "/chat/completions";
        HttpRequest outbound = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(policy.requestTimeoutSeconds()))
                .header("Authorization", "Bearer " + session.apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        try {
            if (stream) {
                HttpResponse<InputStream> upstream = http.send(outbound, HttpResponse.BodyHandlers.ofInputStream());
                copyStream(session, upstream, response);
            } else {
                HttpResponse<byte[]> upstream = http.send(outbound, HttpResponse.BodyHandlers.ofByteArray());
                copyJson(session, upstream, response);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            gateways.finishCall(session.lease(), session.callId(), "cancelled", 0, 0, ErrorCode.AI_PROVIDER_TIMEOUT);
            writeError(response, ErrorCode.AI_PROVIDER_TIMEOUT);
        } catch (java.net.http.HttpTimeoutException ex) {
            gateways.finishCall(session.lease(), session.callId(), "timeout", 0, 0, ErrorCode.AI_PROVIDER_TIMEOUT);
            writeError(response, ErrorCode.AI_PROVIDER_TIMEOUT);
        } catch (IOException ex) {
            log.warn("model gateway upstream failed: {}", ex.toString());
            gateways.finishCall(session.lease(), session.callId(), "failed", 0, 0, ErrorCode.AI_PROVIDER_UNAVAILABLE);
            writeError(response, ErrorCode.AI_PROVIDER_UNAVAILABLE);
        }
    }

    private void copyJson(ModelGatewayService.ProxySession session, HttpResponse<byte[]> upstream,
            HttpServletResponse response) throws IOException {
        byte[] bytes = upstream.body() == null ? new byte[0] : upstream.body();
        int input = 0;
        int output = 0;
        try {
            JsonNode node = bytes.length == 0 ? json.createObjectNode() : json.readTree(bytes);
            JsonNode usage = node.path("usage");
            input = Math.max(0, usage.path("prompt_tokens").asInt(0));
            output = Math.max(0, usage.path("completion_tokens").asInt(0));
        } catch (IOException ignored) {
            // 上游正文无法解析时仍回传原始字节，用量记 0。
        }
        String status = upstream.statusCode() >= 200 && upstream.statusCode() < 300 ? "succeeded" : "failed";
        ErrorCode error = "succeeded".equals(status) ? null : ErrorCode.AI_PROVIDER_UNAVAILABLE;
        if ("succeeded".equals(status)) {
            var latest = gateways.reloadLease(session.lease().leaseId());
            if (latest != null && (latest.usedInputTokens() + input > latest.maxInputTokens()
                    || latest.usedOutputTokens() + output > latest.maxOutputTokens())) {
                status = "budget_exhausted";
            }
        }
        gateways.finishCall(session.lease(), session.callId(), status, input, output, error);
        response.setStatus(upstream.statusCode());
        String contentType = upstream.headers().firstValue("Content-Type").orElse(MediaType.APPLICATION_JSON_VALUE);
        response.setContentType(contentType);
        response.getOutputStream().write(bytes);
    }

    private void copyStream(ModelGatewayService.ProxySession session, HttpResponse<InputStream> upstream,
            HttpServletResponse response) throws IOException {
        response.setStatus(upstream.statusCode());
        response.setContentType(upstream.headers().firstValue("Content-Type").orElse("text/event-stream"));
        int input = 0;
        int output = 0;
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        try (InputStream in = upstream.body(); OutputStream out = response.getOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                out.flush();
                for (int i = 0; i < n; i++) {
                    if (buf[i] == '\n') {
                        int[] usage = usageFromSseLine(line.toByteArray());
                        if (usage != null) {
                            input = usage[0];
                            output = usage[1];
                        }
                        line.reset();
                    } else if (buf[i] != '\r') {
                        line.write(buf[i]);
                    }
                }
            }
            int[] usage = usageFromSseLine(line.toByteArray());
            if (usage != null) {
                input = usage[0];
                output = usage[1];
            }
        }
        String status = upstream.statusCode() >= 200 && upstream.statusCode() < 300 ? "succeeded" : "failed";
        ErrorCode error = "succeeded".equals(status) ? null : ErrorCode.AI_PROVIDER_UNAVAILABLE;
        if ("succeeded".equals(status)) {
            var latest = gateways.reloadLease(session.lease().leaseId());
            if (latest != null && (latest.usedInputTokens() + input > latest.maxInputTokens()
                    || latest.usedOutputTokens() + output > latest.maxOutputTokens())) {
                status = "budget_exhausted";
            }
        }
        gateways.finishCall(session.lease(), session.callId(), status, input, output, error);
    }

    private int[] usageFromSseLine(byte[] raw) {
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (!text.startsWith("data:")) return null;
        String payload = text.substring(5).trim();
        if (payload.isEmpty() || "[DONE]".equals(payload)) return null;
        try {
            JsonNode usage = json.readTree(payload).path("usage");
            if (usage.isMissingNode() || usage.isNull() || !usage.isObject()) return null;
            return new int[] {Math.max(0, usage.path("prompt_tokens").asInt(0)),
                    Math.max(0, usage.path("completion_tokens").asInt(0))};
        } catch (IOException ex) {
            return null;
        }
    }

    private ObjectNode parseBody(byte[] raw) {
        try {
            JsonNode node = json.readTree(raw.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : raw);
            if (!node.isObject()) throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            return (ObjectNode) node;
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    private void writeError(HttpServletResponse response, ErrorCode code) throws IOException {
        if (response.isCommitted()) return;
        response.resetBuffer();
        response.setStatus(code.getHttpStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        var body = json.createObjectNode();
        var error = body.putObject("error");
        error.put("message", code.getMessage());
        error.put("type", code == ErrorCode.MODEL_GATEWAY_BUDGET_EXHAUSTED ? "insufficient_quota" : "invalid_request_error");
        error.put("code", code.getCode());
        response.getOutputStream().write(json.writeValueAsBytes(body));
    }
}

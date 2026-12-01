package cloide.server.module.middleware;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.websocket.AgentConnectionRegistry;
import cloide.server.websocket.AgentMessage;
import cloide.server.websocket.AgentWebSocketSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;

@Component
@RequiredArgsConstructor
public class MiddlewareChannel {
    @Value("${cloide.engineering.recovery:false}")
    private boolean recovering;
    private final MiddlewareService middleware;
    private final AgentConnectionRegistry connections;
    private final ObjectMapper json;
    private final Clock clock;

    public void handle(AgentWebSocketSession session, AgentMessage message) throws IOException {
        if (!connections.isCurrent(session)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        JsonNode payload = message.payload();
        if (payload == null || !payload.isObject()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        if ("middleware.ready".equals(message.type())) {
            if (integer(payload, "protocol_version") != 1) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
            }
            session.enableMiddlewareOps();
            dispatch(session);
            return;
        }
        if (!session.supportsMiddlewareOps()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        String operationId = text(payload, "operation_id");
        if (!MiddlewareService.checkedId(operationId).equals(operationId)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        long serverId = session.serverId();
        switch (message.type()) {
            case "middleware.accepted" -> middleware.accepted(serverId, operationId);
            case "middleware.result" -> {
                middleware.finish(serverId, operationId, text(payload, "status"), payload.get("evidence"),
                        optionalText(payload, "output"));
                send(session, "middleware.result.ack", Map.of("operation_id", operationId));
            }
            default -> throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
    }

    public void wake(long serverId) throws IOException {
        var session = connections.current(serverId);
        if (session.isPresent() && session.get().supportsMiddlewareOps()) {
            dispatch(session.get());
        }
    }

    private void dispatch(AgentWebSocketSession session) throws IOException {
        if (recovering) {
            return;
        }
        var next = middleware.next(session.serverId());
        if (next.isPresent() && connections.isCurrent(session)) {
            send(session, next.get().type(), next.get().payload());
        }
    }

    private void send(AgentWebSocketSession session, String type, Map<String, Object> payload) throws IOException {
        var frame = new AgentMessage(type, UUID.randomUUID().toString(), Instant.now(clock).toString(),
                json.valueToTree(payload));
        session.send(new TextMessage(json.writeValueAsString(frame)));
    }

    private static String text(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        if (!value.isTextual()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value.textValue();
    }

    private static String optionalText(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        return value.isTextual() ? value.textValue() : null;
    }

    private static int integer(JsonNode payload, String field) {
        JsonNode value = payload.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST_PARAMETER);
        }
        return value.intValue();
    }
}

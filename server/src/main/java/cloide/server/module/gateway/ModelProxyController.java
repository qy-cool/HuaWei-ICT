package cloide.server.module.gateway;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/model-gateway/v1")
public class ModelProxyController {
    private final ModelProxyService service;

    @PostMapping("/chat/completions")
    public void completions(HttpServletRequest request, HttpServletResponse response) throws IOException {
        service.complete(request, response);
    }
}

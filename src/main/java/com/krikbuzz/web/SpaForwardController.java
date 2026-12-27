package com.krikbuzz.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Forwards React SPA client routes (without file extensions) to index.html
 * so deep links work when Spring Boot serves the built frontend from one URL.
 */
@Controller
public class SpaForwardController {
    // Exclude /api and /ws so WebSocketHandlerMapping (lower priority than RequestMappingHandlerMapping) handles /ws.
    @RequestMapping(value = {"/{path:(?!api$|ws$)[^\\.]*}", "/matches/{id:[^\\.]*}"})
    public String forwardSpa() {
        return "forward:/index.html";
    }
}

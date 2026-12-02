package dev.statehelm.app;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Serves the Studio UI at the site root. {@code POST /} is the AWS RPC endpoint, and its mapping
 * stops Spring's default welcome page from answering {@code GET /}, so forward explicitly.
 */
@Controller
public class StudioController {

    @GetMapping("/")
    public String index() {
        return "forward:/index.html";
    }
}

package com.yizhaoqi.smartpai.doctor;

import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** SecurityConfig 的 /api/v1/admin/** 规则要求 ADMIN。 */
@RestController
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class SearchReplayController {
    private final SearchReplayService service;

    public SearchReplayController(SearchReplayService service) {
        this.service = service;
    }

    @PostMapping("/api/v1/admin/kbdoctor/search-replay")
    public SearchReplayService.Report replay(@Valid @RequestBody SearchReplayService.Input input, Principal actor) {
        return service.replay(input, actor.getName());
    }
}

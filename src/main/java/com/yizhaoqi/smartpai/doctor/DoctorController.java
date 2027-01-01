package com.yizhaoqi.smartpai.doctor;

import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.UUID;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;

/** SecurityConfig 已要求 /api/v1/admin/** 的调用者具有 ADMIN 角色。 */
@RestController
@RequestMapping("/api/v1/admin/kbdoctor")
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorController {
    private final DoctorService service;
    private final DoctorJournal journal;
    private final DoctorContent content;

    public DoctorController(DoctorService service, DoctorJournal journal, DoctorContent content) {
        this.service = service;
        this.journal = journal;
        this.content = content;
    }

    @PostMapping
    public DoctorJournal.Job diagnose(@Valid @RequestBody Incident input,
                                      @RequestParam(defaultValue = "SOP") Mode mode, Principal actor) {
        return service.diagnose(input, mode, actor.getName());
    }

    @PostMapping("/v2")
    public DoctorJournal.Job diagnoseV2(@Valid @RequestBody Incident input,
                                        @RequestParam(defaultValue = "ADAPTIVE") DoctorV2.Strategy strategy,
                                        @RequestParam(defaultValue = "AMPLE") DoctorV2.Profile profile, Principal actor) {
        return service.diagnoseV2(input, strategy, profile, actor.getName());
    }

    @GetMapping("/{id}")
    public DoctorJournal.Job get(@PathVariable UUID id) {
        return journal.get(id.toString());
    }

    @PostMapping("/{id}/content-check")
    public DoctorContent.Result inspect(@PathVariable UUID id, @Valid @RequestBody Incident input, Principal actor) {
        return content.inspect(id, input, actor.getName());
    }

    @PostMapping("/{id}/approve")
    public DoctorJournal.Job approve(@PathVariable UUID id, @Valid @RequestBody DoctorService.Approval input, Principal actor) {
        return service.approve(id.toString(), input, actor.getName());
    }

    @GetMapping("/{id}/plan")
    public DoctorService.RepairPlan plan(@PathVariable UUID id) {
        return service.plan(id.toString());
    }

    @GetMapping("/recovery")
    public java.util.List<DoctorService.Recovery> recovery() {
        return service.recovery();
    }

    @PostMapping("/{id}/reject")
    public DoctorJournal.Job reject(@PathVariable UUID id, Principal actor) {
        journal.reject(id.toString(), actor.getName());
        return journal.get(id.toString());
    }
}

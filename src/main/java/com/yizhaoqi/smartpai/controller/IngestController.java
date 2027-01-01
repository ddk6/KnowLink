package com.yizhaoqi.smartpai.controller;

import com.yizhaoqi.smartpai.consumer.IngestLedger;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
@RequestMapping("/api/v1/admin/kbdoctor/ingest")
public class IngestController {
    private final IngestLedger ledger;

    @GetMapping("/{ingestTraceId}")
    public IngestLedger.Trace read(@PathVariable UUID ingestTraceId) {
        return ledger.read(ingestTraceId.toString());
    }
}

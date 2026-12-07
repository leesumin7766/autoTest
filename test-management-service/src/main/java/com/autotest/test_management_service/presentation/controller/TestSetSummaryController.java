package com.autotest.test_management_service.presentation.controller;

import com.autotest.test_management_service.application.service.TestSetSummaryService;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/submissions/{id}/test-set-summary")
public class TestSetSummaryController {
    private final TestSetSummaryService service;
    public TestSetSummaryController(TestSetSummaryService service){this.service=service;}
    @GetMapping public ResponseEntity<?> get(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(id,member));
    }
    /** 200: 같은 입력의 완료 요약을 재사용. 202: 새로 시작했거나 이미 진행 중 */
    @PostMapping public ResponseEntity<?> start(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member){
        var started=service.start(id,member);
        return ResponseEntity.status(started.status()).cacheControl(CacheControl.noStore()).body(started.body());
    }
}

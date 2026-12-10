package com.autotest.test_management_service.presentation.controller;

import com.autotest.test_management_service.application.service.ManualReviewService;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/submissions/{id}/manual-reviews")
public class ManualReviewController {
    private final ManualReviewService service;
    public ManualReviewController(ManualReviewService service){this.service=service;}
    @GetMapping public ResponseEntity<?> get(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member,
            @RequestParam(required=false)UUID job){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(id,member,job));}
    /** 본문은 선택: checks(검토 항목), menuJobId(DOC_MENU), executionRunId(DOC_EXECUTION). 없으면 기본 항목 */
    public record StartRequest(List<String> checks,UUID menuJobId,UUID executionRunId){}
    @PostMapping public ResponseEntity<?> start(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member,
            @RequestBody(required=false)StartRequest body){
        var request=body==null?new StartRequest(null,null,null):body;
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.start(id,member,request.checks(),request.menuJobId(),request.executionRunId()));
    }
    @PostMapping("/{job}/pause") public ResponseEntity<?> pause(@PathVariable UUID id,@PathVariable UUID job,@RequestHeader("X-Member-Id")long member){
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.pause(id,member,job));
    }
    @PostMapping("/{job}/resume") public ResponseEntity<?> resume(@PathVariable UUID id,@PathVariable UUID job,@RequestHeader("X-Member-Id")long member){
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.resume(id,member,job));
    }
    public record DecisionRequest(String decision,String note,List<String> targets,String qualityCharacteristic,String severity){}
    @PutMapping("/{job}/candidates/{candidate}/decision") public ResponseEntity<?> decide(@PathVariable UUID id,@PathVariable UUID job,@PathVariable String candidate,
            @RequestHeader("X-Member-Id")long member,@RequestBody DecisionRequest body){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.decide(id,member,job,candidate,body.decision(),body.note(),
            body.targets(),body.qualityCharacteristic(),body.severity()));
    }
    @DeleteMapping("/{job}/candidates/{candidate}/decision") public ResponseEntity<?> clearDecision(@PathVariable UUID id,@PathVariable UUID job,@PathVariable String candidate,
            @RequestHeader("X-Member-Id")long member){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.clearDecision(id,member,job,candidate));
    }
}

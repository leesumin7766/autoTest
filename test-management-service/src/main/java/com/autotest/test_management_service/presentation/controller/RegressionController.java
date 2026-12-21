package com.autotest.test_management_service.presentation.controller;

import com.autotest.test_management_service.application.service.RegressionService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** 08 회귀 시험: 결함리포트 → 결함 대장, 패치 문서 → 결함 수정 여부 대조. */
@RestController
@RequestMapping("/api/submissions/{id}/regression")
public class RegressionController {
    private final RegressionService service;
    public RegressionController(RegressionService service){this.service=service;}

    @GetMapping public ResponseEntity<?> view(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.view(id,member));
    }
    @PostMapping(value="/reports",consumes="multipart/form-data")
    public ResponseEntity<?> uploadReport(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member,
            @RequestParam("file")MultipartFile file,@RequestParam("round")int round){
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.uploadReport(id,member,file,round));
    }
    /** 본문: {"defects":[...]} 시험원이 확인·수정한 결함 목록 */
    @PutMapping("/reports/{report}/defects")
    public ResponseEntity<?> confirm(@PathVariable UUID id,@PathVariable UUID report,@RequestHeader("X-Member-Id")long member,@RequestBody JsonNode body){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.confirmReport(id,member,report,body==null?null:body.path("defects")));
    }
    @PostMapping(value="/artifacts",consumes="multipart/form-data")
    public ResponseEntity<?> uploadArtifact(@PathVariable UUID id,@RequestHeader("X-Member-Id")long member,
            @RequestParam("file")MultipartFile file,@RequestParam("role")String role,
            @RequestParam(value="sourceFileId",required=false)UUID sourceFileId){
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.uploadArtifact(id,member,file,role,sourceFileId));
    }
    @PostMapping("/artifacts/{artifact}/checks")
    public ResponseEntity<?> recheck(@PathVariable UUID id,@PathVariable UUID artifact,@RequestHeader("X-Member-Id")long member){
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.recheck(id,member,artifact));
    }
}

package com.autotest.test_management_service.presentation.controller;

import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.autotest.test_management_service.application.service.ProductKnowledgeService;

import lombok.RequiredArgsConstructor;

/** 01 자료 등록: 로컬 LLM이 등록 자료로 만든 시험별 제품 지식 상태·내용과 다시 만들기. */
@RestController
@RequiredArgsConstructor
public class ProductKnowledgeController {
    private final ProductKnowledgeService service;

    private <T> ResponseEntity<T> response(T value) { return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(value); }

    @GetMapping("/api/submissions/{submission}/product-knowledge")
    public ResponseEntity<?> status(@PathVariable UUID submission, @RequestHeader("X-Member-Id") long member) {
        return response(service.status(submission, member));
    }

    @PostMapping("/api/submissions/{submission}/product-knowledge/regenerate")
    public ResponseEntity<?> regenerate(@PathVariable UUID submission, @RequestHeader("X-Member-Id") long member) {
        return response(service.regenerate(submission, member));
    }
}

package com.autotest.test_management_service.domain.submission;

public enum SubmissionType {
    AGREEMENT,
    FUNCTION_LIST,
    MANUAL,
    CONSULTATION,
    PRODUCT_INFO,
    PRODUCT_DESCRIPTION;

    /** Roles used by the existing preflight, menu tree, TC and AI delivery flow. Other roles are stored only. */
    public boolean isCorePipelineRole() {
        return this == AGREEMENT || this == FUNCTION_LIST || this == MANUAL;
    }
}

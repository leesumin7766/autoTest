package com.autotest.test_management_service.domain.submission;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SubmissionTypeTest {
    @Test
    void onlyExistingFlowRolesAreCorePipelineRoles() {
        assertTrue(SubmissionType.AGREEMENT.isCorePipelineRole());
        assertTrue(SubmissionType.FUNCTION_LIST.isCorePipelineRole());
        assertTrue(SubmissionType.MANUAL.isCorePipelineRole());

        assertFalse(SubmissionType.CONSULTATION.isCorePipelineRole());
        assertFalse(SubmissionType.PRODUCT_INFO.isCorePipelineRole());
        assertFalse(SubmissionType.PRODUCT_DESCRIPTION.isCorePipelineRole());
    }
}

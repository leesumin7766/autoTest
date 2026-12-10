package com.autotest.test_management_service.application.testcase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PrerequisiteBlockTest {
    final ObjectMapper mapper = new ObjectMapper();

    ObjectNode run(String readResult) {
        var snapshot = mapper.createObjectNode(); var items = snapshot.putArray("items");
        var read = items.addObject().put("caseId", "read").put("executionStatus", readResult == null ? "PENDING" : "COMPLETED");
        if (readResult == null) read.putNull("result"); else read.put("result", readResult);
        read.putObject("tc").put("tcId", "TC-001-001");
        var update = items.addObject().put("caseId", "update").put("executionStatus", "PENDING"); update.putNull("result");
        update.putObject("tc").put("tcId", "TC-002-001").putObject("prerequisite").put("caseId", "read").put("tcId", "TC-001-001");
        items.addObject().put("caseId", "plain").put("executionStatus", "PENDING").putObject("tc");
        return snapshot;
    }

    @Test void laterActionIsNotRunWhenItsPrerequisiteFailed() {
        var snapshot = run("F");
        assertTrue(TestExecutionWorker.blockedByPrerequisite(snapshot, "update"));
        var update = snapshot.path("items").get(1);
        assertEquals("BLOCKED", update.path("executionStatus").asText());
        assertTrue(update.path("result").isNull());
        assertEquals("EXECUTION_PREREQUISITE_FAILED", update.path("reasonCode").asText());
        assertTrue(update.path("reason").asText().contains("TC-001-001"));
    }

    @Test void laterActionRunsWhenPrerequisitePassedOrWasNotJudged() {
        for (String result : new String[]{"P", "N/A", null}) {
            var snapshot = run(result);
            assertFalse(TestExecutionWorker.blockedByPrerequisite(snapshot, "update"), String.valueOf(result));
            assertEquals("PENDING", snapshot.path("items").get(1).path("executionStatus").asText());
        }
        assertFalse(TestExecutionWorker.blockedByPrerequisite(run("F"), "plain"));
    }
}

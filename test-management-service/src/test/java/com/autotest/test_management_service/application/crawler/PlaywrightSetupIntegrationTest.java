package com.autotest.test_management_service.application.crawler;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import com.autotest.test_management_service.application.service.DocumentDigest;
import com.autotest.test_management_service.application.service.SubmissionPersistenceService;
import com.autotest.test_management_service.domain.submission.SubmissionId;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

@SpringBootTest(properties = {"s3.enabled=false", "s3.access-key=test", "s3.secret-key=test",
        "product-description.internal-token=local-check-test",
        "playwright.credentials-key-file=./build/test-playwright/credentials.key"})
@AutoConfigureMockMvc
@Transactional
class PlaywrightSetupIntegrationTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> {
            String url = System.getenv().getOrDefault("AUTOTEST_TEST_DATABASE_URL", "jdbc:postgresql://localhost:5432/autotest_test");
            if ("/autotest".equalsIgnoreCase(URI.create(url.substring(5)).getPath()))
                throw new IllegalStateException("Tests require an isolated database");
            return url;
        });
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired SubmissionPersistenceService persistence;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @Autowired PlaywrightCredentialCipher cipher;
    @Autowired RemoteCrawlService remote;
    @Autowired PlaywrightSetupService setups;
    @org.springframework.test.context.bean.override.mockito.MockitoBean LocalCrawlDispatcher dispatcher;
    @Autowired jakarta.persistence.EntityManager entityManager;
    UUID id;
    String endpoint;

    @BeforeEach void seed() {
        id = UUID.randomUUID();
        endpoint = "/api/submissions/" + id + "/playwright-setup";
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES (?,8101,1,'PARSED',now())", id);
        for (String role : List.of("FUNCTION_LIST", "MANUAL"))
            jdbc.update("""
                    INSERT INTO submission_files(file_id,submission_id,role,file_type,file_format,original_filename,
                        mime_type,stored_path,extracted_text,status,uploaded_at)
                    VALUES (?, ?, ?, 'PDF', 'PDF', ?, 'application/pdf', 's3://autotest-docs/test', ?, 'PARSED', now())
                    """, UUID.randomUUID(), id, role, role + ".pdf", "test content " + role);
        String digest = DocumentDigest.of(persistence.findDocumentsBySubmissionId(SubmissionId.of(id)));
        jdbc.update("""
                INSERT INTO submission_ai_deliveries(submission_id,status,attempt_count,preflight_result,verified_document_digest,updated_at)
                VALUES (?,'DELIVERED',1,'{"decision":"READY_WITH_WARNINGS","warnings":[]}'::jsonb,?,now())
                """, id, digest);
    }

    ObjectNode request() {
        ObjectNode body = mapper.createObjectNode();
        body.put("targetUrl", "https://test.example/dashboard"); body.put("loginMethod", "FORM_AUTO");
        body.put("testEnvironmentConfirmed", true); body.put("password", "test-secret-password");
        ObjectNode config = mapper.valueToTree(CrawlAutomation.defaults());
        config.put("username", "qa-admin"); config.put("productVersion", "2.0");
        config.put("loginUrl", "https://test.example/login");
        body.set("automation", config);
        return body;
    }

    String save(ObjectNode body) throws Exception {
        return mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.setup.passwordConfigured").value(true))
                .andReturn().getResponse().getContentAsString();
    }

    @Test void certificateApprovalMatchesMemberAndExactOriginAcrossDocumentSets() throws Exception {
        UUID other=UUID.randomUUID();
        jdbc.update("INSERT INTO submissions(submission_id,member_id,product_id,status,uploaded_at) VALUES(?,8101,1,'PARSED',now())",other);
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,execution_mode,purpose) VALUES(?,?,8101,'COMPLETED',?::jsonb,'test','LOCAL','CONNECTION')",
                UUID.randomUUID(),other,"{\"targetUrl\":\"https://trusted.example/login\",\"automation\":{\"ignoreHTTPSErrors\":true}}");
        String policy=endpoint+"/tls-policy";
        mvc.perform(get(policy).param("targetUrl","https://trusted.example/").header("X-Member-Id",8101)).andExpect(status().isOk()).andExpect(jsonPath("$.ignoreHTTPSErrors").value(true));
        for(String target:List.of("https://trusted.example:8443/","http://trusted.example/","https://other.example/"))
            mvc.perform(get(policy).param("targetUrl",target).header("X-Member-Id",8101)).andExpect(status().isOk()).andExpect(jsonPath("$.ignoreHTTPSErrors").value(false));
        mvc.perform(get(policy).param("targetUrl","https://trusted.example/").header("X-Member-Id",8102)).andExpect(status().isForbidden());
        var setup=request();setup.put("targetUrl","https://trusted.example/");((ObjectNode)setup.path("automation")).put("loginUrl","https://trusted.example/login").put("ignoreHTTPSErrors",false);save(setup);
        mvc.perform(get(policy).param("targetUrl","https://trusted.example/").header("X-Member-Id",8101)).andExpect(status().isOk()).andExpect(jsonPath("$.ignoreHTTPSErrors").value(false));
    }

    @Test void storesEncryptedCredentialReturnsOnlyFlagAndPreservesPasswordOnEdit() throws Exception {
        String response = save(request());
        assertFalse(response.contains("test-secret-password"));
        assertFalse(response.contains("ciphertext"));
        String ciphertext = jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_setups WHERE submission_id=?", String.class, id);
        assertNotEquals("test-secret-password", ciphertext);
        assertEquals("test-secret-password", cipher.decrypt(id, ciphertext));
        var edit = request(); edit.put("password", ""); edit.put("crawlScopeNotes", "dashboard");
        ((ObjectNode)edit.path("automation")).put("ignoreHTTPSErrors",true);
        save(edit);
        assertEquals(ciphertext, jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_setups WHERE submission_id=?", String.class, id));
        mvc.perform(get(endpoint).header("X-Member-Id", "8101")).andExpect(status().isOk())
                .andExpect(jsonPath("$.setup.automation.productVersion").value("2.0"))
                .andExpect(jsonPath("$.setup.automation.ignoreHTTPSErrors").value(true))
                .andExpect(jsonPath("$.setup.password").doesNotExist())
                .andExpect(jsonPath("$.setup.passwordConfigured").value(true));
        mvc.perform(get(endpoint).header("X-Member-Id", "8102")).andExpect(status().isForbidden());
    }

    /** 문서가 바뀌어 다시 사전 검증을 마치면 로그인 설정은 그대로 쓰고, stale 로 보지 않으며 화면 수집도 막지 않는다 */
    @Test void documentChangeKeepsLoginSettingsNotStaleAndDoesNotBlockCrawlStart() throws Exception {
        saveCrawlSetup();
        jdbc.update("UPDATE submission_files SET extracted_text=? WHERE submission_id=? AND role='MANUAL'", "changed manual text", id);
        String changed = DocumentDigest.of(persistence.findDocumentsBySubmissionId(SubmissionId.of(id)));
        // 새 문서에 대한 사전 검증이 끝난 상태를 만든다(판정 본문은 그대로, 검증 지문만 새 문서 것)
        jdbc.update("UPDATE submission_ai_deliveries SET verified_document_digest=? WHERE submission_id=?", changed, id);
        mvc.perform(get(endpoint).header("X-Member-Id", "8101")).andExpect(status().isOk())
                .andExpect(jsonPath("$.setup.stale").value(false));
        assertFalse(setups.get(id, 8101).stale());
        onlineAgent();
        var started = remote.start(id, 8101, null); // one online agent is selected automatically
        assertEquals("QUEUED", started.path("job").path("status").asText());
    }

    @Test void accountOrLoginOriginChangeRequiresNewPasswordAndSwitchToNoLoginDeletesIt() throws Exception {
        save(request());
        var edit = request(); edit.put("password", ""); ((ObjectNode) edit.get("automation")).put("username", "other");
        mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(edit))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PLAYWRIGHT_PASSWORD_REQUIRED"));
        edit = request(); edit.put("password", "");
        ((ObjectNode) edit.get("automation")).put("loginUrl", "https://login.example/login")
                .putArray("allowedOrigins").add("https://login.example");
        mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(edit))).andExpect(status().isBadRequest());
        edit = request(); edit.put("loginMethod", "NONE"); edit.remove("password");
        mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(edit))).andExpect(status().isOk())
                .andExpect(jsonPath("$.setup.passwordConfigured").value(false));
        assertNull(jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_setups WHERE submission_id=?", String.class, id));
    }

    @Test void rejectsUnlistedLoginHostExcessiveCrawlLimitsAndBlockedPreflight() throws Exception {
        for (int seconds : new int[]{1, 60}) {
            var timed = request(); ((ObjectNode) timed.get("automation")).put("pageLoadTimeoutSeconds", seconds);
            mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(timed))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.setup.automation.pageLoadTimeoutSeconds").value(seconds));
        }
        for (int seconds : new int[]{0, 61}) {
            var timed = request(); ((ObjectNode) timed.get("automation")).put("pageLoadTimeoutSeconds", seconds);
            mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(timed))).andExpect(status().isBadRequest());
        }
        var body = request(); ((ObjectNode) body.get("automation")).put("loginUrl", "https://other.example/login");
        mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        body = request(); ((ObjectNode) body.get("automation")).put("maxPages", 501);
        mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        jdbc.update("UPDATE submission_ai_deliveries SET status='BLOCKED' WHERE submission_id=?", id);
        mvc.perform(put(endpoint).header("X-Member-Id", "8101").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(request()))).andExpect(status().isConflict());
    }

    private com.fasterxml.jackson.databind.JsonNode channel(RemoteCrawlService.Provisioned agent,String action,
            ObjectNode body,int expectedStatus) throws Exception {
        UUID nonce=UUID.randomUUID(); long timestamp=java.time.Instant.now().getEpochSecond();
        byte[] key=java.util.Base64.getUrlDecoder().decode(agent.token());
        var envelope=CrawlAgentWire.seal(key,CrawlAgentWire.requestAad(agent.agent().agentId(),action,timestamp,nonce),mapper.writeValueAsBytes(body));
        var result=mvc.perform(post("/api/crawl-agents/"+agent.agent().agentId()+"/channel/"+action)
                .header("X-Agent-Timestamp",timestamp).header("X-Agent-Nonce",nonce)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(envelope)))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsString();
        assertFalse(result.contains("test-secret-password"));
        if(expectedStatus!=200) return mapper.readTree(result);
        return mapper.readTree(CrawlAgentWire.unseal(key,("response\n"+nonce).getBytes(java.nio.charset.StandardCharsets.UTF_8),mapper.readValue(result,CrawlAgentWire.Envelope.class)));
    }
    private RemoteCrawlService.Provisioned onlineAgent() throws Exception {
        var agent=remote.provision(8101,"isolated test PC");
        channel(agent,"heartbeat",mapper.createObjectNode(),200);
        return agent;
    }
    private void saveCrawlSetup() throws Exception {
        var body=request(); ((ObjectNode)body.get("automation")).put("successUrl","https://test.example/dashboard");
        save(body);
    }
    @Test void encryptedWorkerCapturesPagesIdempotentlyAndReturnsOwnedResults() throws Exception {
        saveCrawlSetup();
        var agent=onlineAgent();
        var started=remote.start(id,8101,null); // One online agent is selected automatically.
        assertEquals("QUEUED",started.path("job").path("status").asText());
        var job=channel(agent,"claim",mapper.createObjectNode(),200);
        assertEquals("test-secret-password",job.path("password").asText());
        assertFalse(remote.status(id,8101).toString().contains("test-secret-password"));
        var page=mapper.createObjectNode().put("event","page").put("jobId",job.path("jobId").asText())
                .put("claimToken",job.path("claimToken").asText()).put("pageIndex",0)
                .put("url","https://test.example/dashboard").put("title","Dashboard").put("bodyText","Overview");
        page.putArray("elements");page.putArray("links");
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(4,4,java.awt.image.BufferedImage.TYPE_INT_RGB),"jpeg",bytes);
        page.put("screenshot",java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
        var menu=page.putArray("navigation").addObject().put("kind","LINK").put("url","https://test.example/dashboard")
                .put("frameUrl","https://test.example/dashboard").put("order",0);
        menu.putArray("path").add("System").add("Dashboard");
        String menuKey="a".repeat(64);
        menu.put("menuKey",menuKey);
        page.putObject("screenState").put("screenKey","b".repeat(64)).put("readiness","READY");
        page.putObject("transition").put("menuKey",menuKey).put("outcome","CONFIRMED");
        menu.put("url","https://outside.example/blocked");
        channel(agent,"event",page,400);
        menu.put("url","https://test.example/dashboard");
        channel(agent,"event",page,200);channel(agent,"event",page,200);
        assertEquals(1,remote.status(id,8101).path("job").path("pageCount").asInt());
        UUID jobId=UUID.fromString(job.path("jobId").asText());
        String menuEndpoint="/api/submissions/"+id+"/playwright-crawls/"+jobId+"/menu-tree";
        mvc.perform(get(menuEndpoint).header("X-Member-Id",8101)).andExpect(status().isOk())
                .andExpect(jsonPath("$.nodes[0].children[0].title").value("Dashboard"))
                .andExpect(jsonPath("$.nodes[0].children[0].status").value("CAPTURED"))
                .andExpect(jsonPath("$.nodes[0].children[0].pageIndex").value(0));
        mvc.perform(get(menuEndpoint).header("X-Member-Id",8102)).andExpect(status().isForbidden());
        mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/"+UUID.randomUUID()+"/menu-tree").header("X-Member-Id",8101))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/"+jobId+"/pages/0/screenshot").header("X-Member-Id",8101))
                .andExpect(status().isOk()).andExpect(content().contentType("image/jpeg"));
        mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/"+jobId+"/pages/0/screenshot").header("X-Member-Id",8102))
                .andExpect(status().isForbidden());
        var complete=mapper.createObjectNode().put("jobId",jobId.toString()).put("claimToken",job.path("claimToken").asText())
                .put("event","complete").put("stopReason","PAGE_LIMIT");
        complete.putObject("result").putObject("collectionLanguage").put("status","KOREAN_CONFIRMED").put("detected","ko").put("browserLocale","ko-KR").put("switched",true).put("unexpected","private");
        channel(agent,"event",complete,200);
        var recordedLanguage=remote.status(id,8101).path("job").path("crawlResult").path("collectionLanguage");
        assertEquals("ko",recordedLanguage.path("detected").asText());assertFalse(recordedLanguage.has("unexpected"));
        assertEquals("COMPLETED",remote.status(id,8101).path("job").path("status").asText());
        assertNull(jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_jobs WHERE job_id=?",String.class,jobId));
        channel(agent,"event",page,409);
        // Resume keeps original captures and credentials are reloaded, never recovered from old results.
        jdbc.update("UPDATE playwright_crawl_jobs SET created_at=now()-interval '5 seconds' WHERE job_id=?",jobId);
        String resumeEndpoint="/api/submissions/"+id+"/playwright-crawls/"+jobId+"/resume";
        String resumeBody=mapper.writeValueAsString(java.util.Map.of("executionMode","REMOTE","agentId",agent.agent().agentId()));
        mvc.perform(post(resumeEndpoint).header("X-Member-Id",8102).contentType(MediaType.APPLICATION_JSON).content(resumeBody)).andExpect(status().isForbidden());
        var resumed=mapper.readTree(mvc.perform(post(resumeEndpoint).header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(resumeBody)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertEquals(1,resumed.path("job").path("pageCount").asInt());assertEquals(jobId.toString(),resumed.path("job").path("crawlResult").path("resumedFrom").asText());assertTrue(resumed.path("job").path("elapsedMs").asLong()>=4000);
        var capabilities=mapper.createObjectNode();capabilities.putArray("capabilities").add("crawl-resume-v1");
        var continuation=channel(agent,"claim",capabilities,200);assertEquals(1,continuation.path("resume").path("pages").size());
        assertEquals(1,continuation.path("resume").path("pageCount").asInt());assertNotEquals(job.path("claimToken"),continuation.path("claimToken"));
        channel(agent,"event",page,409);
        var heartbeat=mapper.createObjectNode().put("event","heartbeat").put("jobId",continuation.path("jobId").asText()).put("claimToken",continuation.path("claimToken").asText());
        heartbeat.putObject("progress").put("stage","LOADING").put("current","작업 → 목록").put("remaining",3);channel(agent,"event",heartbeat,200);
        assertEquals("LOADING",remote.status(id,8101).path("job").path("crawlResult").path("progress").path("stage").asText());
        heartbeat.withObject("progress").put("stage","LANGUAGE").put("current","한국어 우선 설정 확인");channel(agent,"event",heartbeat,200);
        assertEquals("LANGUAGE",remote.status(id,8101).path("job").path("crawlResult").path("progress").path("stage").asText());
        page.put("jobId",continuation.path("jobId").asText()).put("claimToken",continuation.path("claimToken").asText()).put("pageIndex",1);channel(agent,"event",page,200);
        assertEquals(2,remote.status(id,8101).path("job").path("pageCount").asInt());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM playwright_crawl_pages WHERE job_id=?",Integer.class,jobId));
        complete.put("jobId",continuation.path("jobId").asText()).put("claimToken",continuation.path("claimToken").asText()).put("stopReason","DONE");channel(agent,"event",complete,200);
        assertEquals(1,remote.status(id,8101).path("job").path("crawlResult").path("preservedCount").asInt());
        assertFalse(remote.status(id,8101).path("job").path("resumeAvailable").asBoolean());
        remote.resume(id,8101,jobId,agent.agent().agentId(),"REMOTE");
        assertFalse(channel(agent,"claim",mapper.createObjectNode(),200).has("jobId"));
        assertEquals("AGENT_UPDATE_REQUIRED",remote.status(id,8101).path("job").path("errorCode").asText());
        // Targeted retry accepts server-recorded failures only and requires a capable agent.
        var skipped=mapper.createArrayNode();var missed=skipped.addObject().put("menuKey","retry-menu").put("stage","CAPTURING").put("reason","CAPTURE_TIMEOUT");missed.putArray("path").add("관리").add("목록");
        jdbc.update("UPDATE playwright_crawl_jobs SET crawl_result=crawl_result||jsonb_build_object('skipped',?::jsonb) WHERE job_id=?",skipped.toString(),jobId);
        String retryEndpoint="/api/submissions/"+id+"/playwright-crawls/"+jobId+"/retry";
        var retryRequest=mapper.createObjectNode().put("executionMode","REMOTE").put("agentId",agent.agent().agentId().toString()).put("scope","SELF");retryRequest.putArray("menuKeys").add("unknown");
        mvc.perform(post(retryEndpoint).header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(retryRequest.toString())).andExpect(status().isBadRequest());
        retryRequest.putArray("menuKeys").add("retry-menu");
        mvc.perform(post(retryEndpoint).header("X-Member-Id",8102).contentType(MediaType.APPLICATION_JSON).content(retryRequest.toString())).andExpect(status().isForbidden());
        mvc.perform(post(retryEndpoint).header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(retryRequest.toString())).andExpect(status().isOk());
        assertFalse(channel(agent,"claim",capabilities,200).has("jobId"));
        mvc.perform(post(retryEndpoint).header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(retryRequest.toString())).andExpect(status().isOk());
        capabilities.withArray("capabilities").add("crawl-targeted-retry-v1");
        var targeted=channel(agent,"claim",capabilities,200);
        assertEquals("SELF",targeted.path("retrySelection").path("scope").asText());assertEquals("retry-menu",targeted.path("retrySelection").path("targets").get(0).path("menuKey").asText());
        assertEquals(1,targeted.path("resume").path("pageCount").asInt());assertEquals(1,targeted.path("resume").path("skipped").size());
    }
    @Test void workerCannotReplayRequestsUseOtherAgentOrFinishCanceledJob() throws Exception {
        saveCrawlSetup(); var agent=onlineAgent();remote.start(id,8101,agent.agent().agentId());
        var job=channel(agent,"claim",mapper.createObjectNode(),200);
        var event=mapper.createObjectNode().put("jobId",job.path("jobId").asText()).put("claimToken",job.path("claimToken").asText()).put("event","heartbeat");
        var other=onlineAgent();channel(other,"event",event,409);
        UUID nonce=UUID.randomUUID();long timestamp=java.time.Instant.now().getEpochSecond();
        var envelope=CrawlAgentWire.seal(java.util.Base64.getUrlDecoder().decode(agent.token()),
                CrawlAgentWire.requestAad(agent.agent().agentId(),"heartbeat",timestamp,nonce),"{}".getBytes());
        for(int expected:new int[]{200,401})
            mvc.perform(post("/api/crawl-agents/"+agent.agent().agentId()+"/channel/heartbeat")
                    .header("X-Agent-Timestamp",timestamp).header("X-Agent-Nonce",nonce).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(envelope))).andExpect(status().is(expected));
        remote.cancel(id,8101,UUID.fromString(job.path("jobId").asText()));
        channel(agent,"event",event,409);
        remote.revoke(8101,agent.agent().agentId());
        channel(agent,"heartbeat",mapper.createObjectNode(),401);
    }
    @Test void workerRejectsExpiredLeaseAndRevalidatesDocumentBeforeClaim() throws Exception {
        saveCrawlSetup();var agent=onlineAgent();remote.start(id,8101,agent.agent().agentId());
        var job=channel(agent,"claim",mapper.createObjectNode(),200);
        UUID jobId=UUID.fromString(job.path("jobId").asText());
        jdbc.update("UPDATE playwright_crawl_jobs SET lease_expires_at=now()-interval '1 second' WHERE job_id=?",jobId);
        channel(agent,"event",mapper.createObjectNode().put("event","heartbeat").put("jobId",jobId.toString())
                .put("claimToken",job.path("claimToken").asText()),409);
        assertEquals("FAILED",remote.status(id,8101).path("job").path("status").asText());
        remote.start(id,8101,agent.agent().agentId());
        jdbc.update("UPDATE submission_files SET extracted_text='changed after queuing' WHERE submission_id=? AND role='MANUAL'",id);
        entityManager.clear();
        assertFalse(channel(agent,"claim",mapper.createObjectNode(),200).has("password"));
        assertEquals("DOCUMENT_VERSION_MISMATCH",remote.status(id,8101).path("job").path("errorCode").asText());
    }
    /** 2026-11-08 운영 결함: 넘기기(복호화) 실패 시 작업이 QUEUED 로 남아 10분간 다음 시도를 CRAWL_ALREADY_ACTIVE 로 막던 문제 */
    @Test void localDispatchFailureFailsTheJobImmediatelyInsteadOfLeavingItQueued() throws Exception {
        save(request());
        jdbc.update("UPDATE playwright_crawl_setups SET password_ciphertext='v1:AAAAAAAAAAAAAAAA:AAAA' WHERE submission_id=?",id);
        var failure=assertThrows(RuntimeException.class,()->remote.start(id,8101,null,"LOCAL","CRAWL",null));
        assertNotNull(failure);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM playwright_crawl_jobs WHERE submission_id=? AND status IN ('QUEUED','RUNNING')",Integer.class,id));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM playwright_crawl_jobs WHERE submission_id=? AND status='FAILED' AND password_ciphertext IS NULL",Integer.class,id));
        org.mockito.Mockito.verify(dispatcher,org.mockito.Mockito.never()).dispatch(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
        // 다음 시도는 '이미 실행 중'으로 막히지 않고 같은 원인으로 다시 실패한다
        var again=assertThrows(RuntimeException.class,()->remote.start(id,8101,null,"LOCAL","CRAWL",null));
        assertFalse(again.getMessage()!=null&&again.getMessage().contains("기존 작업"));
    }
    ObjectNode sessionRequest(String secret) {
        ObjectNode body = request(); body.put("loginMethod", "SSO"); body.put("password", secret);
        body.put("targetUrl", "https://test.example/?_vercel_share=abc123");
        ((ObjectNode) body.get("automation")).put("username", "").put("loginUrl", "");
        return body;
    }

    @Test void sessionLoginStoresNormalizedHeadersAndSendsThemOnlyToSessionCapableAgents() throws Exception {
        save(sessionRequest("{\"headers\":{\"x-vercel-protection-bypass\":\"bypass-secret\",\"Host\":\"evil\"}}"));
        String stored=cipher.decrypt(id,jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_setups WHERE submission_id=?",String.class,id));
        assertFalse(stored.contains("evil"));
        assertTrue(stored.contains("bypass-secret"));
        var agent=onlineAgent();
        var saved=sessionRequest(""); saved.remove("password");
        var draft=mapper.treeToValue(saved,PlaywrightSetupService.SetupRequest.class); // empty secret: the saved session is used
        remote.start(id,8101,agent.agent().agentId(),"REMOTE","LOGIN",draft);
        // An agent without crawl-session-v1 cannot run it.
        assertTrue(channel(agent,"claim",mapper.createObjectNode(),200).isEmpty());
        assertEquals("AGENT_UPDATE_REQUIRED",jdbc.queryForObject("SELECT error_code FROM playwright_crawl_jobs WHERE submission_id=? AND purpose='LOGIN'",String.class,id));
        remote.start(id,8101,agent.agent().agentId(),"REMOTE","LOGIN",draft);
        var claim=mapper.createObjectNode(); claim.putArray("capabilities").add("crawl-session-v1");
        var payload=channel(agent,"claim",claim,200);
        assertEquals("bypass-secret",payload.path("session").path("headers").path("x-vercel-protection-bypass").asText());
        assertFalse(payload.has("password"));
        assertEquals("https://test.example/?_vercel_share=abc123",payload.path("targetUrl").asText());
        var failed=mapper.createObjectNode().put("event","failed").put("jobId",payload.path("jobId").asText()).put("claimToken",payload.path("claimToken").asText())
                .put("errorCode","SESSION_EXPIRED").put("blockedHost","vercel.com");
        channel(agent,"event",failed,200);
        var row=jdbc.queryForMap("SELECT error_code,check_result::text AS result FROM playwright_crawl_jobs WHERE job_id=?::uuid",payload.path("jobId").asText());
        assertEquals("SESSION_EXPIRED",row.get("error_code"));
        assertTrue(String.valueOf(row.get("result")).contains("vercel.com"));
    }

    @Test void interactiveCaptureRunsOnlyOnRemotePcAndStoresTheCapturedSession() throws Exception {
        var draft=mapper.treeToValue(sessionRequest("{\"capture\":true}"),PlaywrightSetupService.SetupRequest.class);
        var local=assertThrows(com.autotest.test_management_service.application.productdescription.ProductDescriptionException.class,
                ()->remote.start(id,8101,null,"LOCAL","LOGIN",draft));
        assertEquals("SESSION_CAPTURE_REMOTE_ONLY",local.code());
        var agent=onlineAgent();
        remote.start(id,8101,agent.agent().agentId(),"REMOTE","LOGIN",draft);
        var claim=mapper.createObjectNode(); claim.putArray("capabilities").add("crawl-session-v1");
        var payload=channel(agent,"claim",claim,200);
        assertTrue(payload.path("captureSession").asBoolean());
        assertFalse(payload.has("session")); assertFalse(payload.has("password"));
        var done=mapper.createObjectNode().put("event","complete").put("jobId",payload.path("jobId").asText()).put("claimToken",payload.path("claimToken").asText());
        var result=done.putObject("result").put("httpStatus",200).put("loginVerified",true).put("elapsedMs",200000);
        result.putObject("session").putArray("cookies").addObject().put("name","sid").put("value","captured-cookie").put("domain","test.example");
        channel(agent,"event",done,200);
        var check=remote.status(id,8101).path("checks").path("LOGIN");
        assertEquals("COMPLETED",check.path("status").asText());
        assertTrue(check.path("result").path("sessionCaptured").asBoolean());
        assertFalse(remote.status(id,8101).toString().contains("captured-cookie"));
        // Saving the session-login setup without typing anything attaches the captured session.
        var body=sessionRequest(""); body.remove("password");
        save(body);
        String stored=cipher.decrypt(id,jdbc.queryForObject("SELECT password_ciphertext FROM playwright_crawl_setups WHERE submission_id=?",String.class,id));
        assertTrue(stored.contains("captured-cookie"));
    }
    @Test void connectionCheckNeedsOnlyUrlAndUsesLocalRunnerWithoutRegisteringAgent() throws Exception {
        var draft=new PlaywrightSetupService.SetupRequest("https://test.example/login","NONE","","","","",true);
        var status=remote.start(id,8101,null,"LOCAL","CONNECTION",draft);
        var check=status.path("checks").path("CONNECTION");
        assertEquals("RUNNING",check.path("status").asText());
        assertEquals("현재 서버",check.path("agentName").asText());
        var payload=org.mockito.ArgumentCaptor.forClass(com.fasterxml.jackson.databind.JsonNode.class);
        org.mockito.Mockito.verify(dispatcher).dispatch(payload.capture(),org.mockito.ArgumentMatchers.any());
        assertFalse(payload.getValue().has("password"));
        assertEquals("CONNECTION",payload.getValue().path("purpose").asText());
        var event=mapper.createObjectNode().put("event","complete").put("jobId",check.path("jobId").asText())
                .put("claimToken",payload.getValue().path("claimToken").asText());
        event.putObject("result").put("httpStatus",401).put("elapsedMs",150);
        mvc.perform(post("/api/internal/playwright-crawls/events").header("X-Internal-Token","wrong")
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(event))).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/internal/playwright-crawls/events").header("X-Internal-Token","local-check-test")
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(event))).andExpect(status().isOk());
        var completed=remote.status(id,8101).path("checks").path("CONNECTION");
        assertEquals("COMPLETED",completed.path("status").asText());
        assertEquals(401,completed.path("result").path("httpStatus").asInt());
        assertTrue(remote.status(id,8101).path("pages").isEmpty());
    }
    @Test void checkTraceIsStoredCleanAndReadSeparately() throws Exception {
        var draft=new PlaywrightSetupService.SetupRequest("https://test.example/login","NONE","","","","",true);
        var check=remote.start(id,8101,null,"LOCAL","CONNECTION",draft).path("checks").path("CONNECTION");
        var payload=org.mockito.ArgumentCaptor.forClass(com.fasterxml.jackson.databind.JsonNode.class);
        org.mockito.Mockito.verify(dispatcher).dispatch(payload.capture(),org.mockito.ArgumentMatchers.any());
        String jpeg=java.util.Base64.getEncoder().encodeToString(new byte[]{(byte)0xff,(byte)0xd8,(byte)0xff,(byte)0xe0,1,2,3});
        var event=mapper.createObjectNode().put("event","heartbeat").put("jobId",check.path("jobId").asText()).put("claimToken",payload.getValue().path("claimToken").asText());
        var trace=event.putObject("trace");
        trace.putArray("steps").addObject().put("label","접속 결과 화면").put("url","https://user:pw@test.example/app?_vercel_share=secret#x").put("shot",jpeg);
        ((com.fasterxml.jackson.databind.node.ArrayNode)trace.path("steps")).addObject().put("label","가짜 그림").put("shot","PHN2Zz4=");
        trace.putArray("blocked").addObject().put("url","https://api.other.example/v1/auth?token=1").put("method","POST").put("reason","OTHER_SITE_REQUEST");
        trace.putArray("checks").addObject().put("rule","서버 응답").put("ok",true).put("detail","HTTP 200");
        mvc.perform(post("/api/internal/playwright-crawls/events").header("X-Internal-Token","local-check-test")
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(event))).andExpect(status().isOk());
        var running=mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/"+check.path("jobId").asText()+"/trace").header("X-Member-Id",8101))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var stored=mapper.readTree(running).path("trace");
        assertEquals("https://test.example/app",stored.path("steps").get(0).path("url").asText());
        assertEquals(jpeg,stored.path("steps").get(0).path("shot").asText());
        assertFalse(stored.path("steps").get(1).has("shot"),"only JPEG screenshots are kept");
        assertEquals("https://api.other.example/v1/auth",stored.path("blocked").get(0).path("url").asText());
        assertFalse(running.contains("secret"));
        var list=remote.status(id,8101).path("checks").path("CONNECTION");
        assertTrue(list.path("hasTrace").asBoolean());
        assertFalse(list.toString().contains(jpeg),"the polled status never carries screenshots");
        mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/"+check.path("jobId").asText()+"/trace").header("X-Member-Id",9999)).andExpect(status().is4xxClientError());
    }
    @Test void crawlReviewIsRelayedAndOnlyCleanVerdictsAndLoginEvidenceAreStored() throws Exception {
        UUID job=UUID.randomUUID(), token=UUID.randomUUID();
        String digest=jdbc.queryForObject("SELECT verified_document_digest FROM submission_ai_deliveries WHERE submission_id=?",String.class,id);
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,page_count,execution_mode,purpose,claim_token,lease_expires_at) VALUES (?,?,8101,'RUNNING',?::jsonb,?,0,'LOCAL','CRAWL',?,now()+interval '1 minute')",
                job,id,"{\"targetUrl\":\"https://test.example/\",\"automation\":{\"maxPages\":10,\"allowedOrigins\":[],\"excludePaths\":[],\"includePaths\":[]}}",digest,token);
        java.util.function.Function<com.fasterxml.jackson.databind.node.ObjectNode,com.fasterxml.jackson.databind.JsonNode> send=event->{
            try{return mapper.readTree(mvc.perform(post("/api/internal/playwright-crawls/events").header("X-Internal-Token","local-check-test")
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(event.put("jobId",job.toString()).put("claimToken",token.toString()))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));}
            catch(Exception failure){throw new IllegalStateException(failure);}
        };
        var ask=mapper.createObjectNode().put("event","review").put("product","https://test.example");
        ask.putArray("items").addObject().put("id","a1").put("kind","NO_STATE_CHANGE");
        var started=send.apply(ask);
        com.fasterxml.jackson.databind.JsonNode answer=started;
        if(started.path("reviewing").asBoolean()){
            for(int i=0;i<100&&!answer.path("done").asBoolean();i++){Thread.sleep(100);answer=send.apply(mapper.createObjectNode().put("event","review-result"));}
            assertTrue(answer.path("done").asBoolean(),"the review always ends (verdicts or an error code)");
        }
        assertTrue(answer.has("error")||answer.has("verdicts"));
        String jpeg=java.util.Base64.getEncoder().encodeToString(new byte[]{(byte)0xff,(byte)0xd8,(byte)0xff,(byte)0xe0,1,2,3});
        var page=mapper.createObjectNode().put("event","page").put("pageIndex",0).put("url","https://test.example/a").put("title","A").put("bodyText","a").put("screenshot",jpeg);
        page.putArray("elements");page.putArray("links");
        page.putObject("screenState").put("screenKey","e".repeat(64)).put("readiness","READY");
        page.putObject("transition").put("outcome","NO_STATE_CHANGE").put("menuKey","f".repeat(64)).putObject("review").put("by","CLAUDE").put("verdict","EXPECTED").put("reason","현재 화면 메뉴").put("extra","x");
        send.apply(page);
        var stored=mapper.readTree(jdbc.queryForObject("SELECT nav_transition::text FROM playwright_crawl_pages WHERE job_id=?",String.class,job)).path("review");
        assertEquals("EXPECTED",stored.path("verdict").asText());
        assertFalse(stored.has("extra"),"only the known review fields are kept");
        var done=mapper.createObjectNode().put("event","complete").put("stopReason","DONE");
        var result=done.putObject("result");
        var list=result.putArray("reviews");
        list.addObject().put("by","CLAUDE").put("verdict","NO_RESPONSE").put("kind","NO_STATE_CHANGE").put("reason","r".repeat(900)).putArray("path").add("메뉴").add("고장");
        list.addObject().put("by","SOMEONE").put("verdict","EXPECTED").put("kind","NO_STATE_CHANGE").put("reason","x").putArray("path");
        result.putObject("reviewUsage").put("input",1200).put("output",80);
        result.put("reviewError","not a code");
        result.put("unreviewedCount",99);
        send.apply(done);
        var summary=mapper.readTree(jdbc.queryForObject("SELECT crawl_result::text FROM playwright_crawl_jobs WHERE job_id=?",String.class,job));
        assertEquals(1,summary.path("reviews").size());
        assertEquals(400,summary.path("reviews").get(0).path("reason").asText().length());
        assertEquals(1200,summary.path("reviewUsage").path("input").asInt());
        assertFalse(summary.has("reviewError"));
        assertEquals(20,summary.path("unreviewedCount").asInt(),"LLM 미검증 count is kept, bounded by the review limit");
        var readiness=mapper.readTree(mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/review-readiness").header("X-Member-Id",8101))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(readiness.path("ready").asBoolean(true),"no review service in this test: the screen is told it is not ready");
        assertTrue(readiness.path("skipCode").asText().startsWith("REVIEW_"));
        mvc.perform(get("/api/submissions/"+id+"/playwright-crawls/review-readiness").header("X-Member-Id",9999)).andExpect(status().is4xxClientError());
        UUID failed=UUID.randomUUID();
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,page_count,execution_mode,purpose,claim_token,lease_expires_at) VALUES (?,?,8101,'RUNNING','{}'::jsonb,?,0,'LOCAL','CRAWL',?,now()+interval '1 minute')",failed,id,digest,token);
        var failure=mapper.createObjectNode().put("event","failed").put("errorCode","LOGIN_REJECTED").put("jobId",failed.toString()).put("claimToken",token.toString());
        failure.putObject("login").put("outcome","REJECTED").put("authStatus",422).put("elapsedMs",3100).put("path","/login?next=secret");
        mvc.perform(post("/api/internal/playwright-crawls/events").header("X-Internal-Token","local-check-test").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(failure))).andExpect(status().isOk());
        var login=mapper.readTree(jdbc.queryForObject("SELECT check_result::text FROM playwright_crawl_jobs WHERE job_id=?",String.class,failed)).path("login");
        assertEquals(422,login.path("authStatus").asInt());
        assertFalse(login.has("path"),"a path with a query is dropped");
    }
    @Test void remoteLoginProbeAcceptsDraftWithoutSavingAndRequiresLoginProof() throws Exception {
        var agent=onlineAgent();
        var draft=mapper.treeToValue(request(),PlaywrightSetupService.SetupRequest.class);
        remote.start(id,8101,agent.agent().agentId(),"REMOTE","LOGIN",draft);
        var payload=channel(agent,"claim",mapper.createObjectNode(),200);
        assertEquals("LOGIN",payload.path("purpose").asText());
        assertEquals("test-secret-password",payload.path("password").asText());
        assertNull(mvc.perform(get(endpoint).header("X-Member-Id",8101)).andReturn().getResponse().getErrorMessage());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM playwright_crawl_setups WHERE submission_id=?",Integer.class,id));
        var event=mapper.createObjectNode().put("event","complete").put("jobId",payload.path("jobId").asText()).put("claimToken",payload.path("claimToken").asText());
        event.putObject("result").put("httpStatus",200).put("loginVerified",false);
        channel(agent,"event",event,200);
        assertEquals("FAILED",remote.status(id,8101).path("checks").path("LOGIN").path("status").asText());
    }
    @Test void integratedFunctionalMenuValidatesEvidenceReviewsAndExportsSixColumns() throws Exception {
        UUID crawl=UUID.randomUUID();String digest=jdbc.queryForObject("SELECT verified_document_digest FROM submission_ai_deliveries WHERE submission_id=?",String.class,id);
        jdbc.update("INSERT INTO playwright_crawl_jobs(job_id,submission_id,member_id,status,setup_snapshot,document_digest,page_count,execution_mode,purpose) VALUES (?,?,8101,'COMPLETED','{}'::jsonb,?,1,'LOCAL','CRAWL')",crawl,id,digest);
        String key="d".repeat(64);
        var nav=mapper.createArrayNode();nav.addObject().put("kind","BUTTON").put("menuKey",key).put("location","HEADER").putArray("path").add("도움말");
        jdbc.update("INSERT INTO playwright_crawl_pages(job_id,page_index,url,title,body_text,elements,links,screenshot,navigation) VALUES (?,0,'https://test.example/','Test','도움말을 조회할 수 있습니다.','[]'::jsonb,'[]'::jsonb,?,?::jsonb)",crawl,new byte[]{(byte)255,(byte)216,(byte)255},nav.toString());
        String base="/api/submissions/"+id+"/functional-menu";
        var start=mapper.createObjectNode().put("crawlJobId",crawl.toString()).put("productName","검증 제품").put("mode","EXTERNAL");
        var created=mapper.readTree(mvc.perform(post(base).header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(start.toString())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String job=created.path("job").path("jobId").asText();String endpoint=base+"/"+job;
        var rows=mapper.createArrayNode();var row=rows.addObject().put("functionName","도움말 조회").put("menuDescription","도움말을 조회하는 기능").put("location","HEADER");
        row.putArray("menuPath").add("도움말");row.putArray("matchedMenuKeys").add(key);row.putArray("reviewNotes");row.putArray("evidence").addObject().put("sourceId","menu:"+key).put("quote","거짓 근거");
        var imported=mapper.createObjectNode().put("revision",0);imported.set("rows",rows);
        mvc.perform(post(endpoint+"/import").header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(imported.toString())).andExpect(status().isBadRequest());
        ((ObjectNode)row.path("evidence").get(0)).put("quote","도움말");
        var response=mapper.readTree(mvc.perform(post(endpoint+"/import").header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(imported.toString())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        var edit=mapper.createObjectNode().put("revision",response.path("job").path("revision").asInt());edit.set("rows",response.path("job").path("output").path("rows"));
        jdbc.update("UPDATE functional_menu_jobs SET output=jsonb_set(output,'{completionStatus}','\"PARTIAL\"') WHERE job_id=?",UUID.fromString(job));
        mvc.perform(put(endpoint+"/approval").header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(edit.toString())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MENU_PARTIAL_NOT_APPROVABLE"));
        mvc.perform(get(endpoint+"/download?draft=true").header("X-Member-Id",8101)).andExpect(status().isOk());
        jdbc.update("UPDATE functional_menu_jobs SET output=jsonb_set(output,'{completionStatus}','\"COMPLETE\"') WHERE job_id=?",UUID.fromString(job));
        mvc.perform(put(endpoint+"/approval").header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(edit.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.job.status").value("APPROVED"));
        mvc.perform(put(endpoint+"/draft").header("X-Member-Id",8101).contentType(MediaType.APPLICATION_JSON).content(edit.toString())).andExpect(status().isConflict());
        byte[] bytes=mvc.perform(get(endpoint+"/download").header("X-Member-Id",8101)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))){assertEquals(6,book.getSheetAt(0).getRow(0).getLastCellNum());assertEquals("메뉴 설명",book.getSheetAt(0).getRow(0).getCell(5).getStringCellValue());assertEquals("검증 제품",book.getSheetAt(0).getRow(1).getCell(0).getStringCellValue());assertEquals("도움말을 조회하는 기능",book.getSheetAt(0).getRow(1).getCell(5).getStringCellValue());}
        mvc.perform(get(endpoint+"/download").header("X-Member-Id",8102)).andExpect(status().isForbidden());
        jdbc.update("UPDATE submission_files SET extracted_text='changed' WHERE submission_id=? AND role='MANUAL'",id);entityManager.clear();
        mvc.perform(get(endpoint+"/download").header("X-Member-Id",8101)).andExpect(status().isConflict());
    }
}

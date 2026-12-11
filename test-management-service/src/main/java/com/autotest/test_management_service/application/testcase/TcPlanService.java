package com.autotest.test_management_service.application.testcase;

import com.autotest.test_management_service.application.productdescription.ProductDescriptionException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 05 시험 계획. TC는 템플릿에서 나와 제품과 딱 맞지 않으므로, 실행 전에 LLM(manual-review 의 llm_models 용도 tc-plan: Claude 또는 로컬 Qwen)이 기능마다
 * TC 목록과 02 수집 화면을 보고 TC별로 실행(EXECUTE)·해당 없음 제안(NOT_APPLICABLE)·자료 필요(NEEDS_INPUT)·수동(MANUAL)을 정한다.
 * 계획은 TC 세트당 한 번 만들고, 시험 준비(TestExecutionService.prepare) 때 시험원이 직접 정하지 않은 TC에만 반영한다.
 */
@Service
public class TcPlanService {
    static final Set<String> DECISIONS=Set.of("EXECUTE","NOT_APPLICABLE","NEEDS_INPUT","MANUAL");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MenuTcService cases;
    private final String endpoint, token;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ExecutorService runner=Executors.newSingleThreadExecutor();
    /** Anthropic: 4 features at once. A local model answers one request at a time, so it gets one. */
    private final ExecutorService remoteCalls=Executors.newFixedThreadPool(4), localCalls=Executors.newSingleThreadExecutor();

    public TcPlanService(JdbcTemplate jdbc,ObjectMapper mapper,MenuTcService cases,
            @Value("${MANUAL_REVIEW_SERVICE_URL:http://localhost:8007}")String endpoint,
            @Value("${product-description.internal-token:}")String token){
        this.jdbc=jdbc;this.mapper=mapper;this.cases=cases;this.endpoint=endpoint.replaceAll("/+$","");this.token=token;
    }
    @PostConstruct void recover(){
        try{jdbc.update("UPDATE tc_test_plans SET status='INTERRUPTED',updated_at=now() WHERE status='RUNNING'");}catch(Exception ignored){}
    }
    @PreDestroy void close(){runner.shutdownNow();remoteCalls.shutdownNow();localCalls.shutdownNow();}

    private static ProductDescriptionException error(HttpStatus status,String code,String message){return new ProductDescriptionException(status,code,message);}

    public ObjectNode view(UUID submission,long member,UUID set){
        cases.status(submission,member,set);
        var rows=jdbc.query("SELECT status,crawl_job_id,plan::text,updated_at FROM tc_test_plans WHERE set_id=? AND submission_id=? AND member_id=?",
            (rs,n)->{var value=mapper.createObjectNode().put("status",rs.getString(1)).put("crawlJobId",rs.getString(2)).put("updatedAt",rs.getTimestamp(4).toInstant().toString());
                value.set("plan",read(rs.getString(3)));return value;},set,submission,member);
        var out=mapper.createObjectNode();
        if(rows.isEmpty())out.put("status","NONE");else out.setAll(rows.getFirst());
        out.put("configured",configured());
        out.put("screensAvailable",latestCrawl(submission,member)!=null);
        if(configured())out.set("model",model());
        return out;
    }

    /** The newest completed 02 crawl with captured screens; the plan reads its screens. Null when there is none. */
    private UUID latestCrawl(UUID submission,long member){
        var crawl=jdbc.query("SELECT j.job_id FROM playwright_crawl_jobs j WHERE j.submission_id=? AND j.member_id=? AND "+com.autotest.test_management_service.application.crawler.CrawlUsage.usable("j")+" AND EXISTS(SELECT 1 FROM playwright_crawl_pages p WHERE p.job_id=j.job_id) ORDER BY j.created_at DESC LIMIT 1",
            (rs,n)->UUID.fromString(rs.getString(1)),submission,member);
        return crawl.isEmpty()?null:crawl.getFirst();
    }

    public ObjectNode start(UUID submission,long member,UUID set){return start(submission,member,set,false);}

    /** all=false keeps the features already planned for this set and asks Claude only for the failed or missing ones. */
    public ObjectNode start(UUID submission,long member,UUID set,boolean all){
        var source=cases.status(submission,member,set).path("set");
        if(source.path("stale").asBoolean())throw error(HttpStatus.CONFLICT,"EXECUTION_SOURCE_CHANGED","메뉴트리·문서가 변경되었습니다. TC를 다시 생성하세요.");
        if(!configured())throw error(HttpStatus.SERVICE_UNAVAILABLE,"TC_PLAN_NOT_CONFIGURED","Claude 검토 서비스가 설정되지 않았습니다.");
        UUID crawlJob=latestCrawl(submission,member);
        var plan=mapper.createObjectNode().put("startedAt",Instant.now().toString()).put("featureCount",0).put("doneCount",0);var kept=plan.putArray("features");
        plan.set("model",model());
        if(!all){
            var previous=jdbc.query("SELECT crawl_job_id,plan::text FROM tc_test_plans WHERE set_id=?",(rs,n)->new Object[]{rs.getString(1),rs.getString(2)},set);
            // A different crawl means different screens: plan everything again.
            if(!previous.isEmpty()&&Objects.equals(previous.getFirst()[0],crawlJob==null?null:crawlJob.toString()))
                for(var feature:read((String)previous.getFirst()[1]).path("features"))if(!feature.has("error")&&feature.has("decisions"))kept.add(feature);
            plan.put("doneCount",kept.size()).put("reusedCount",kept.size());
        }
        int changed=jdbc.update("""
            INSERT INTO tc_test_plans(set_id,submission_id,member_id,status,crawl_job_id,plan) VALUES(?,?,?,'RUNNING',?,?::jsonb)
            ON CONFLICT(set_id) DO UPDATE SET status='RUNNING',crawl_job_id=EXCLUDED.crawl_job_id,plan=EXCLUDED.plan,updated_at=now()
            WHERE tc_test_plans.status<>'RUNNING'""",set,submission,member,crawlJob,plan.toString());
        if(changed==0)throw error(HttpStatus.CONFLICT,"TC_PLAN_RUNNING","시험 계획을 만드는 중입니다.");
        var output=source.path("output");
        runner.submit(()->run(set,output,crawlJob));
        return view(submission,member,set);
    }

    /** One Claude call per action feature; the plan row is updated as each feature finishes. */
    void run(UUID set,JsonNode output,UUID crawlJob){
        var plan=mapper.createObjectNode();
        try{
            plan=(ObjectNode)read(jdbc.queryForObject("SELECT plan::text FROM tc_test_plans WHERE set_id=?",String.class,set));
            var pages=crawlJob==null?List.<ObjectNode>of():pages(crawlJob);
            Map<String,List<JsonNode>> groups=new LinkedHashMap<>();
            for(var tc:output.path("testCases"))if(!tc.path("featureId").asText().startsWith("scope:"))groups.computeIfAbsent(tc.path("featureId").asText(),k->new ArrayList<>()).add(tc);
            Map<String,JsonNode> features=new HashMap<>();output.path("features").forEach(f->features.put(f.path("featureId").asText(),f));
            plan.put("featureCount",groups.size());save(set,plan,"RUNNING");
            final var shared=plan;
            var calls="ollama".equals(plan.path("model").path("provider").asText())?localCalls:remoteCalls;
            var futures=new ArrayList<CompletableFuture<Void>>();
            Set<String> done=new HashSet<>();plan.path("features").forEach(f->done.add(f.path("featureId").asText()));
            for(var entry:groups.entrySet()){
                if(done.contains(entry.getKey()))continue;
                var feature=features.getOrDefault(entry.getKey(),mapper.createObjectNode());
                futures.add(CompletableFuture.runAsync(()->{
                    var result=planFeature(output.path("productName").asText(),entry.getKey(),feature,entry.getValue(),pages,crawlJob);
                    synchronized(shared){((ArrayNode)shared.path("features")).add(result);shared.put("doneCount",shared.path("doneCount").asInt()+1);save(set,shared,"RUNNING");}
                },calls));
            }
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            int failed=0;var totals=mapper.createObjectNode();var counts=mapper.createObjectNode();
            for(var f:plan.path("features")){
                if(f.has("error"))failed++;
                f.path("usage").fields().forEachRemaining(e->totals.put(e.getKey(),totals.path(e.getKey()).asLong()+e.getValue().asLong()));
                for(var d:f.path("decisions"))counts.put(d.path("decision").asText(),counts.path(d.path("decision").asText()).asInt()+1);
            }
            plan.set("usage",totals);plan.set("counts",counts);plan.put("finishedAt",Instant.now().toString());
            save(set,plan,failed==0?"COMPLETED":failed==groups.size()?"FAILED":"PARTIAL");
        }catch(Exception failure){
            plan.put("error","TC_PLAN_FAILED");save(set,plan,"FAILED");
        }
    }

    private ObjectNode planFeature(String product,String featureId,JsonNode feature,List<JsonNode> tcs,List<ObjectNode> pages,UUID crawlJob){
        var first=tcs.getFirst();
        var result=mapper.createObjectNode().put("featureId",featureId);result.set("featurePath",first.path("featurePath").deepCopy());
        var payload=mapper.createObjectNode().put("product",product);
        var info=payload.putObject("feature");info.set("featurePath",first.path("featurePath").deepCopy());
        info.put("functionName",feature.path("functionName").asText(last(first.path("featurePath"))))
            .put("description",feature.path("description").asText(first.path("scopeDescription").asText("")));
        var prerequisite=first.path("prerequisite");
        if(prerequisite.isObject())info.put("prerequisite","선행 TC "+prerequisite.path("tcId").asText()+" 통과. "+prerequisite.path("reason").asText());
        var page=pick(pages,first.path("featurePath"),feature.path("matchedMenuKeys"));
        // Login is not a menu: its screen is the crawler's first page when that page is the login form.
        if(page==null&&"로그인".equals(first.path("featureType").asText())&&!pages.isEmpty()&&pages.getFirst().path("url").asText().matches("(?i).*(login|signin|sign-in|auth).*"))page=pages.getFirst();
        var screen=payload.putObject("screen");
        if(page!=null){
            screen.put("url",page.path("url").asText()).put("bodyText",page.path("bodyText").asText());screen.set("menuPath",page.path("labels"));
            var image=jdbc.query("SELECT screenshot FROM playwright_crawl_pages WHERE job_id=? AND page_index=?",(rs,n)->rs.getBytes(1),crawlJob,page.path("pageIndex").asInt());
            if(!image.isEmpty()&&image.getFirst()!=null)screen.put("image",Base64.getEncoder().encodeToString(image.getFirst()));
            result.putObject("screen").put("pageIndex",page.path("pageIndex").asInt()).put("url",page.path("url").asText());
        }
        Map<String,String> caseIds=new HashMap<>();var list=payload.putArray("cases");
        for(var tc:tcs){
            if(list.size()>=40)break;
            caseIds.put(tc.path("tcId").asText(),tc.path("id").asText());
            list.addObject().put("tcId",tc.path("tcId").asText()).put("ruleId",tc.path("ruleId").asText()).put("scenario",tc.path("scenario").asText())
                .put("inputs",tc.path("inputs").asText()).put("expectedResult",tc.path("expectedResult").asText());
        }
        try{
            var response=http.send(HttpRequest.newBuilder(URI.create(endpoint+"/tc-plans")).header("X-Internal-Token",token).header("Content-Type","application/json")
                .timeout(Duration.ofSeconds(1800)).POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build(),HttpResponse.BodyHandlers.ofString());
            var answer=mapper.readTree(response.body());
            if(response.statusCode()!=200){
                String code=answer.path("detail").asText("");
                return result.put("error",code.matches("[A-Z][A-Z0-9_]{2,59}")?code:"TC_PLAN_HTTP_"+response.statusCode());
            }
            result.put("model",answer.path("model").asText()).put("promptVersion",answer.path("promptVersion").asText());result.set("usage",answer.path("usage"));
            var decisions=result.putArray("decisions");
            for(var d:answer.path("decisions")){
                String caseId=caseIds.get(d.path("tcId").asText());
                if(caseId==null||!DECISIONS.contains(d.path("decision").asText()))continue;
                var row=decisions.addObject().put("caseId",caseId).put("tcId",d.path("tcId").asText()).put("decision",d.path("decision").asText())
                    .put("answered",d.path("answered").asBoolean()).put("reason",limit(d.path("reason").asText(),400)).put("evidence",limit(d.path("evidence").asText(),400))
                    .put("check",limit(d.path("check").asText(),400));
                var steps=row.putArray("steps");for(var s:d.path("steps"))if(steps.size()<10)steps.add(limit(s.asText(),200));
                var missing=row.putArray("missing");for(var m:d.path("missing"))if(missing.size()<8)missing.add(limit(m.asText(),150));
            }
            return result;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();return result.put("error","TC_PLAN_UNAVAILABLE");}
        catch(Exception failure){return result.put("error","TC_PLAN_UNAVAILABLE");}
    }

    /** The model assigned to tc-plan right now ({provider, model, paid}); empty when the review service does not answer. */
    private JsonNode model(){
        try{
            var response=http.send(HttpRequest.newBuilder(URI.create(endpoint+"/llm-models")).header("X-Internal-Token",token).timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==200){var use=mapper.readTree(response.body()).path("uses").path("tc-plan");
                if(use.isObject())return mapper.createObjectNode().put("provider",use.path("provider").asText()).put("model",use.path("model").asText()).put("paid",use.path("paid").asBoolean(true));}
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}catch(Exception ignored){}
        return mapper.createObjectNode();
    }
    private List<ObjectNode> pages(UUID job){
        return jdbc.query("SELECT page_index,url,nav_transition::text,left(body_text,6000) FROM playwright_crawl_pages WHERE job_id=? ORDER BY page_index",(rs,n)->{
            var page=mapper.createObjectNode().put("pageIndex",rs.getInt(1)).put("url",rs.getString(2)).put("bodyText",rs.getString(4)==null?"":rs.getString(4));
            var transition=read(rs.getString(3));var labels=page.putArray("labels");
            for(var step:transition.path("steps"))labels.add(step.path("label").asText());
            page.put("menuKey",transition.path("menuKey").asText(""));
            return page;},job);
    }

    /** The collected screen of a feature: its menu key, else the deepest menu label of its path reached by the crawler's last click. */
    static ObjectNode pick(List<ObjectNode> pages,JsonNode path,JsonNode menuKeys){
        Set<String> keys=new HashSet<>();if(menuKeys!=null)menuKeys.forEach(k->keys.add(k.asText()));
        for(var page:pages)if(!keys.isEmpty()&&keys.contains(page.path("menuKey").asText()))return page;
        for(int depth=path.size()-2;depth>=1;depth--){
            String wanted=norm(path.get(depth).asText());
            for(var page:pages){var labels=page.path("labels");if(!labels.isEmpty()&&norm(labels.get(labels.size()-1).asText()).equals(wanted))return page;}
            for(var page:pages)for(var label:page.path("labels"))if(norm(label.asText()).equals(wanted))return page;
        }
        return null;
    }
    private static String norm(String text){return text==null?"":text.replaceAll("\\s+"," ").strip().toLowerCase(Locale.ROOT);}
    private static String last(JsonNode path){return path.isArray()&&!path.isEmpty()?path.get(path.size()-1).asText():"";}
    private static String limit(String text,int size){return text==null?"":text.length()>size?text.substring(0,size):text;}
    private JsonNode read(String text){try{return text==null?mapper.createObjectNode():mapper.readTree(text);}catch(Exception bad){return mapper.createObjectNode();}}
    private void save(UUID set,ObjectNode plan,String status){
        jdbc.update("UPDATE tc_test_plans SET plan=?::jsonb,status=?,updated_at=now() WHERE set_id=?",plan.toString(),status,set);
    }
    private boolean configured(){
        try{URI uri=URI.create(endpoint);return !token.isBlank()&&"http".equals(uri.getScheme())&&Set.of("manual-review-service","localhost","127.0.0.1").contains(uri.getHost());}
        catch(Exception invalid){return false;}
    }

    /** Decisions by caseId from a finished plan of this TC set (empty when there is none). */
    public Map<String,JsonNode> decisions(UUID set){
        var rows=jdbc.query("SELECT plan::text FROM tc_test_plans WHERE set_id=? AND status IN ('COMPLETED','PARTIAL','INTERRUPTED')",(rs,n)->rs.getString(1),set);
        Map<String,JsonNode> out=new HashMap<>();
        if(rows.isEmpty())return out;
        var plan=read(rows.getFirst());
        for(var feature:plan.path("features"))for(var d:feature.path("decisions")){
            var copy=(ObjectNode)d.deepCopy();copy.put("model",feature.path("model").asText());out.put(d.path("caseId").asText(),copy);
        }
        return out;
    }

    /** Applies a plan decision to a run item, unless the tester chose the mode for this TC (that always wins). */
    static void apply(ObjectNode item,JsonNode decision){
        if(decision==null)return;
        var tc=(ObjectNode)item.path("tc");
        if("EXECUTE".equals(decision.path("decision").asText())){
            if(!decision.path("steps").isEmpty()){
                var guide=((ObjectNode)tc.path("executionPlan")).putObject("testPlan");
                guide.set("steps",decision.path("steps").deepCopy());guide.put("check",decision.path("check").asText()).put("reason",decision.path("reason").asText()).put("model",decision.path("model").asText());
            }
            return;
        }
        if(tc.path("executionDecision").isObject()||!"PENDING".equals(item.path("executionStatus").asText()))return;
        String why=decision.path("reason").asText(),evidence=decision.path("evidence").asText();
        var plan=item.putObject("testPlan");plan.setAll((ObjectNode)decision.deepCopy());
        switch(decision.path("decision").asText()){
            case "MANUAL"->item.put("executionStatus","MANUAL").put("executionMode","MANUAL").put("reasonCode","EXECUTION_PLAN_MANUAL")
                .put("reason","시험 계획(LLM): 수동 시험 — "+why);
            case "NOT_APPLICABLE"->item.put("executionStatus","EXCLUDED").put("judgmentStatus","NEEDS_REVIEW").put("proposedResult","N/A").put("reasonCode","EXECUTION_PLAN_NOT_APPLICABLE")
                .put("reason","시험 계획(LLM): 해당 없음 제안 — "+why+(evidence.isBlank()?"":" (근거: "+evidence+")"));
            case "NEEDS_INPUT"->{
                String context=TcExecutionContext.status(tc);
                if(TcExecutionContext.COMPLETE.equals(context))return;
                var missing=new ArrayList<String>();decision.path("missing").forEach(m->missing.add(m.asText()));
                item.put("executionStatus","NEEDS_CONTEXT").put("judgmentStatus","NOT_EXECUTED").put("reasonCode","EXECUTION_PLAN_NEEDS_INPUT")
                    .put("reason","시험 계획(LLM): 시험 자료 필요 — "+(missing.isEmpty()?why:String.join(", ",missing)));
            }
            default->{}
        }
    }
}

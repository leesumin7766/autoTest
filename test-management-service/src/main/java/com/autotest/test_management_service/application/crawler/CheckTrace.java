package com.autotest.test_management_service.application.crawler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.Base64;
import java.util.Set;

/**
 * 연결·로그인 테스트 과정 기록을 저장하기 전에 정리한다. 실행기가 보낸 값은 믿지 않는다:
 * 주소는 query·fragment·계정 정보를 떼고, 화면은 JPEG만 크기 제한 안에서 받고, 글자는 길이를 자른다.
 */
final class CheckTrace {
    private static final int SHOT_BYTES=400*1024;
    private static final Set<String> BLOCK_REASONS=Set.of("OTHER_SITE_PAGE","OTHER_SITE_REQUEST","WRITE_REQUEST");
    private static final Set<String> METHODS=Set.of("GET","HEAD","OPTIONS","POST","PUT","PATCH","DELETE");
    private CheckTrace(){}

    static ObjectNode clean(ObjectMapper mapper,JsonNode source){
        if(source==null||!source.isObject())return null;
        ObjectNode out=mapper.createObjectNode();
        ArrayNode steps=out.putArray("steps");
        for(JsonNode step:limit(source.path("steps"),8)){
            ObjectNode item=steps.addObject().put("label",text(step.path("label"),80)).put("note",text(step.path("note"),200))
                    .put("url",plainUrl(step.path("url").asText(""))).put("title",text(step.path("title"),160)).put("at",clamp(step.path("at").asLong(),0,900_000));
            String shot=step.path("shot").asText("");
            if(!shot.isEmpty()&&shot.length()<=SHOT_BYTES*4/3+4&&jpeg(shot))item.put("shot",shot);
        }
        ArrayNode responses=out.putArray("responses");
        for(JsonNode response:limit(source.path("responses"),12))
            responses.addObject().put("url",plainUrl(response.path("url").asText(""))).put("status",(int)clamp(response.path("status").asLong(),0,599)).put("at",clamp(response.path("at").asLong(),0,900_000));
        ArrayNode blocked=out.putArray("blocked");
        for(JsonNode item:limit(source.path("blocked"),12)){
            String reason=item.path("reason").asText(),method=item.path("method").asText();
            if(BLOCK_REASONS.contains(reason)&&METHODS.contains(method))
                blocked.addObject().put("url",plainUrl(item.path("url").asText(""))).put("method",method).put("reason",reason);
        }
        ArrayNode checks=out.putArray("checks");
        for(JsonNode check:limit(source.path("checks"),20))
            checks.addObject().put("rule",text(check.path("rule"),80)).put("ok",check.path("ok").asBoolean()).put("detail",text(check.path("detail"),300));
        return out;
    }
    /** 보여 줄 주소: http/https 의 origin+경로만 */
    static String plainUrl(String value){
        try{
            URI uri=URI.create(value);
            if(!Set.of("http","https").contains(String.valueOf(uri.getScheme()).toLowerCase(java.util.Locale.ROOT))||uri.getHost()==null)return "";
            String path=uri.getRawPath()==null||uri.getRawPath().isEmpty()?"/":uri.getRawPath();
            String result=uri.getScheme()+"://"+uri.getHost()+(uri.getPort()<0?"":":"+uri.getPort())+path;
            return result.length()>2048?result.substring(0,2048):result;
        }catch(RuntimeException invalid){return "";}
    }
    private static Iterable<JsonNode> limit(JsonNode array,int max){
        java.util.List<JsonNode> items=new java.util.ArrayList<>();
        if(array.isArray())for(JsonNode item:array){if(items.size()>=max)break;if(item.isObject())items.add(item);}
        return items;
    }
    private static String text(JsonNode value,int max){String text=value.isTextual()?value.asText():"";return text.length()>max?text.substring(0,max):text;}
    private static long clamp(long value,long min,long max){return Math.max(min,Math.min(max,value));}
    private static boolean jpeg(String base64){
        try{byte[] head=Base64.getDecoder().decode(base64.substring(0,Math.min(base64.length(),8)));return head.length>=3&&(head[0]&0xff)==0xff&&(head[1]&0xff)==0xd8&&(head[2]&0xff)==0xff;}
        catch(IllegalArgumentException invalid){return false;}
    }
}

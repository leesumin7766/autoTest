package com.autotest.test_management_service.application.crawler;

/** 03 메뉴트리·04 TC 계획·06 매뉴얼 검토가 쓸 수 있는 02 화면 수집의 조건(SQL). 한곳에서 정해 세 화면이 같은 수집을 본다 */
public final class CrawlUsage {
    private CrawlUsage() {}
    /** 완료된 CRAWL 이고, 사용자가 '사용'을 골랐거나 아직 고르지 않았는데 정상 종료(빠진 화면 없음)인 것. '사용 안 함'은 빠진다 */
    public static String usable(String alias) {
        String a = alias == null || alias.isEmpty() ? "" : alias + ".";
        return "(" + a + "purpose='CRAWL' AND " + a + "status='COMPLETED' AND COALESCE(" + a + "usage_decision, CASE WHEN "
                + a + "crawl_result->>'coverageStatus'='COMPLETE' THEN 'USE' ELSE 'SKIP' END)='USE')";
    }
    /** 이미 메뉴트리·TC 계획·매뉴얼 검토에 쓰인 수집(지우면 그 결과의 근거가 사라진다) */
    public static String inUse(String jobIdExpression) {
        return "(EXISTS(SELECT 1 FROM functional_menu_jobs f WHERE f.crawl_job_id=" + jobIdExpression + ")"
                + " OR EXISTS(SELECT 1 FROM tc_test_plans t WHERE t.crawl_job_id=" + jobIdExpression + ")"
                + " OR EXISTS(SELECT 1 FROM manual_review_jobs m WHERE m.options->>'crawlJobId'=(" + jobIdExpression + ")::text))";
    }
}

package local.work;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DailyBriefingTest {
    @TempDir Path temporary;
    Store store; WorkService service; Reports reports;
    @BeforeEach void open() throws Exception {
        store = new Store(temporary.resolve("test.db"));
        service = new WorkService(store, new KoreaTime(Clock.fixed(Instant.parse("2026-11-06T00:00:00Z"), ZoneOffset.UTC)), new JiraClient(new Config(temporary.resolve("none"), Map.of())));
        reports = new Reports(service);
    }
    @AfterEach void close() throws Exception { store.close(); }
    @Test void briefingContainsDailyMeetingFactsWithoutOperationsOrDeadlines() {
        service.activity(Json.obj("title", "CI 리포트 오류를 확인했습니다", "date", "2026-11-05"));
        ObjectNode previous = service.task(Json.obj("title", "CI 리포트 오류 확인"));
        service.plan(Json.obj("date", "2026-11-05", "taskIds", List.of(Json.text(previous, "id"))));
        ObjectNode task = service.task(Json.obj("title", "리포트 수정 결과 검토", "due", "2026-11-07"));
        service.plan(Json.obj("taskIds", List.of(Json.text(task, "id"))));
        service.job(Json.obj("title", "비공개 작업 결과", "result", "자동 실행 결과"));
        store.put("sync", Json.obj("id", "jira", "at", "2026-11-06T00:00:00Z", "ok", true));
        service.dailyNote(Json.obj("problems", "테스트 환경에 연결되지 않습니다", "help", "실행 권한이 필요합니다", "decisions", "배포 날짜를 정해야 합니다"));
        String text = reports.briefing(service.time.today());
        for (String expected : List.of("진행한 일", "2026-11-05", "CI 리포트 오류", "오늘", "리포트 수정 결과 검토", "테스트 환경", "실행 권한", "배포 날짜")) assertTrue(text.contains(expected), expected);
        for (String removed : List.of("검토할 작업 결과", "진행 상황과 마감", "마지막 확인", "자동 실행 결과", "마감 2026-11-07")) assertFalse(text.contains(removed), removed);
    }
    @Test void emptyAdditionalSectionsAreOmittedAndExistingNotesArePreserved() {
        service.dailyNote(Json.obj("text", "팀에 공유할 변경 사항"));
        service.dailyNote(Json.obj("help", "환경 확인 요청"));
        String text = reports.daily(service.time.today());
        assertTrue(text.contains("팀에 공유할 변경 사항")); assertTrue(text.contains("환경 확인 요청"));
        assertFalse(text.contains("발생한 문제")); assertFalse(text.contains("결정이 필요한 사항"));
    }
    @Test void plannedTaskNotesFollowTheDateAndTaskInDailyAndBriefing() {
        LocalDate today = service.time.today(), tomorrow = today.plusDays(1);
        String first = Json.text(service.task(Json.obj("title","고객 검증","jiraKey","CTS-7")),"id");
        String second = Json.text(service.task(Json.obj("title","보고서 작성")),"id");
        service.plan(Json.obj("date",today.toString(),"taskIds",List.of(first,second)));
        service.plan(Json.obj("date",tomorrow.toString(),"taskIds",List.of(first)));
        service.dailyNote(Json.obj("text","기존 공유 기록"));
        service.planNote(Json.obj("date",today.toString(),"taskId",first,"text","샘플 분석 완료\n실행 권한 확인 요청"));
        service.planNote(Json.obj("date",today.toString(),"taskId",second,"text","초안 검토 요청"));
        String taskLine = "- 고객 검증 (CTS-7)\n  샘플 분석 완료\n  실행 권한 확인 요청";
        assertTrue(reports.daily(today).contains(taskLine));
        assertTrue(reports.briefing(today).contains(taskLine));
        assertTrue(reports.daily(today).contains("- 보고서 작성\n  초안 검토 요청"));
        assertFalse(reports.daily(tomorrow).contains("샘플 분석 완료"));

        service.plan(Json.obj("date",today.toString(),"taskIds",List.of(second,first)));
        assertTrue(reports.daily(today).indexOf("초안 검토 요청") < reports.daily(today).indexOf("샘플 분석 완료"));
        assertEquals("샘플 분석 완료\n실행 권한 확인 요청",Json.text(service.state(today).path("planNotes"),first));
        service.plan(Json.obj("date",today.toString(),"taskIds",List.of(second)));
        assertFalse(reports.daily(today).contains("샘플 분석 완료"));
        assertThrows(IllegalArgumentException.class,()->service.planNote(Json.obj("date",today.toString(),"taskId",first,"text","잘못된 저장")));
        service.plan(Json.obj("date",today.toString(),"taskIds",List.of(first,second)));
        assertTrue(reports.daily(today).contains(taskLine));
        service.planNote(Json.obj("date",today.toString(),"taskId",first,"text",""));
        assertFalse(reports.daily(today).contains("샘플 분석 완료"));
        assertTrue(reports.daily(today).contains("기존 공유 기록"));
    }
    @Test void performedPlannedAndUnplannedWorkContainsTitlesWithoutAgentMessages() {
        ObjectNode planned = service.task(Json.obj("title", "보고서 기능 검토", "jiraKey", "CTS-1"));
        ObjectNode manual = service.task(Json.obj("title", "팀 회의 준비"));
        service.plan(Json.obj("date", "2026-11-05", "taskIds", List.of(Json.text(planned, "id"), Json.text(manual, "id"))));
        store.put("issue", Json.obj("id", "CTS-2", "title", "CI 결과 조회 개선"));
        for (String source : List.of("codex", "claude")) {
            session(source, "planned", "CTS-1");
            session(source, "extra", "CTS-2");
        }
        session("claude", "named", "CTS-3");
        store.put("issue", Json.obj("id", "CTS-3", "title", ""));
        store.put("session", Json.obj("id", "claude:named", "name", "CTS-3 설정 오류 수정"));
        for(String key:List.of("CTS-2","CTS-3"))new WorkLedger(service).add(Json.obj("date","2026-11-05","workId","jira:"+key,"outcome","progress"));
        session("codex", "unlinked", "");
        new WorkLedger(service).record(Json.obj("date","2026-11-05","workId",Json.text(manual,"id"),"outcome","progress"));
        service.activity(Json.obj("date", "2026-11-05", "title", "에이전트가 작성한 상세 수행 결과", "source", "claude", "session", "no-title"));
        String text = reports.briefing(service.time.today());
        assertTrue(text.contains("- CTS-1 보고서 기능 검토\n- 팀 회의 준비\n- CTS-2 CI 결과 조회 개선\n- CTS-3 설정 오류 수정\n"));
        assertEquals(1, text.split("CTS-1", -1).length - 1);
        assertEquals(1, text.split("CTS-2", -1).length - 1);
        assertFalse(text.contains("상세 수행 결과")); assertFalse(text.contains("긴 대화 원문")); assertFalse(text.contains("이름 없는 세션"));
        assertFalse(text.contains("메시지")); assertFalse(text.contains("세션 개수"));
    }
    @Test void yesterdayPlanWithoutActivityIsShownAsUnconfirmed() {
        service.activity(Json.obj("date", "2026-11-04", "title", "이틀 전 기록"));
        ObjectNode task = service.task(Json.obj("title", "어제 계획한 업무"));
        service.plan(Json.obj("date", "2026-11-05", "taskIds", List.of(Json.text(task, "id"))));
        for (String text : List.of(reports.daily(service.time.today()), reports.briefing(service.time.today()))) {
            assertTrue(text.contains("2026-11-05 목요일"));
            assertTrue(text.contains("- 어제 계획한 업무 (수행 확인 전)\n"));
            assertFalse(text.contains("확인된 수행 내용이 없습니다"));
            assertFalse(text.contains("이틀 전 기록"));
        }
        assertTrue(new WorkLedger(service).worklogCandidates(LocalDate.of(2026, 11, 5)).isEmpty());
    }
    @Test void confirmedWorkTakesPrecedenceOverAnUnconfirmedPlanForTheSameIssue() {
        String date = "2026-11-05";
        ObjectNode planned = service.task(Json.obj("jiraKey", "CTS-1", "title", "계획한 업무"));
        ObjectNode skipped = service.task(Json.obj("title", "미착수한 업무"));
        ObjectNode removed = service.task(Json.obj("title", "계획에서 뺀 업무"));
        service.plan(Json.obj("date", date, "taskIds", List.of(Json.text(planned, "id"), Json.text(skipped, "id"), Json.text(removed, "id"))));
        service.plan(Json.obj("date", date, "taskIds", List.of(Json.text(planned, "id"), Json.text(skipped, "id"))));
        new WorkLedger(service).record(Json.obj("date", date, "workId", Json.text(planned, "id"), "shareNote", "공유할 진행 상황"));
        new WorkLedger(service).record(Json.obj("date", date, "workId", Json.text(skipped, "id"), "outcome", "not-started"));
        store.put("workDay", Json.obj("id", "separate-work", "date", date, "workId", "session:claude:extra",
                "jiraKey", "CTS-1", "title", "수행한 업무", "outcome", "progress"));
        String text = reports.briefing(service.time.today());
        assertTrue(text.contains("- CTS-1 수행한 업무\n  공유할 진행 상황\n"));
        assertEquals(1, text.lines().filter(line -> line.startsWith("- CTS-1 ")).count());
        assertFalse(text.contains("수행 확인 전"));
        assertFalse(text.contains("미착수한 업무"));
        assertFalse(text.contains("계획에서 뺀 업무"));
    }
    @Test void performedWorkNotesAreSharedUnderTheWorkOnTheSelectedDate() {
        String date = "2026-11-05";
        ObjectNode task = service.task(Json.obj("title", "보고서 검토"));
        String taskId = Json.text(task, "id");
        service.plan(Json.obj("date", date, "taskIds", List.of(taskId)));
        WorkLedger ledger = new WorkLedger(service);
        ObjectNode planned = ledger.record(Json.obj("date", date, "workId", taskId, "shareNote", "초안 확인\n검증 도움 요청"));
        assertEquals("unconfirmed", Json.text(planned, "outcome"));
        ObjectNode extra = ledger.add(Json.obj("date", date, "title", "회의 자료 준비", "outcome", "progress", "note", "기존 수행 메모"));
        ledger.record(Json.obj("date", date, "workId", Json.text(extra, "workId"), "shareNote", "의견 취합 중"));
        ledger.record(Json.obj("date", date, "workId", Json.text(extra, "workId"), "outcome", "done"));
        service.plan(Json.obj("date", "2026-11-06", "taskIds", List.of(taskId)));
        ledger.record(Json.obj("date", "2026-11-06", "workId", taskId, "shareNote", "다른 날짜의 수행 메모"));
        for (String text : List.of(reports.daily(service.time.today()), reports.briefing(service.time.today()))) {
            assertTrue(text.contains("- 보고서 검토 (수행 확인 전)\n  초안 확인\n  검증 도움 요청\n"));
            assertTrue(text.contains("- 회의 자료 준비\n  의견 취합 중\n"));
            assertFalse(text.contains("기존 수행 메모"));
            assertFalse(text.contains("다른 날짜의 수행 메모"));
        }
        ObjectNode cleared = ledger.record(Json.obj("date", date, "workId", Json.text(extra, "workId"), "shareNote", ""));
        assertEquals("done", Json.text(cleared, "outcome"));
        assertFalse(reports.briefing(service.time.today()).contains("의견 취합 중"));
    }
    @Test void sampleRequirementKeysAndAutomatedSessionsNeverBecomeBriefingIssues() {
        session("claude", "sample1", "REQ-001"); session("codex", "sample2", "REQ-002");
        store.put("issue", Json.obj("id", "CTS-99", "title", "자동 평가에서만 언급된 실제 이슈"));
        store.put("evidence", Json.obj("id", "automated", "date", "2026-11-05", "source", "claude", "session", "judge", "cwd", "D:\\Git\\lct\\.ct-verify\\baseline\\llm_judge", "role", "assistant", "text", "CTS-99 평가", "issueKeys", List.of("CTS-99")));
        store.put("issue", Json.obj("id", "CTS-2", "title", "실제 진행한 업무")); session("codex", "actual", "CTS-2");
        new WorkLedger(service).add(Json.obj("date","2026-11-05","workId","jira:CTS-2","outcome","progress"));
        String text = reports.briefing(service.time.today());
        assertFalse(text.contains("REQ-001")); assertFalse(text.contains("REQ-002")); assertFalse(text.contains("CTS-99"));
        assertTrue(text.contains("CTS-2 실제 진행한 업무"));
    }
    @Test void automatedSessionsDoNotReplaceLatestWorkingDay() {
        service.activity(Json.obj("date", "2026-11-04", "title", "최근 실제 업무"));
        store.put("activity", Json.obj("id", "judge-activity", "date", "2026-11-05", "source", "claude", "session", "judge", "title", "평가 결과"));
        store.put("evidence", Json.obj("id", "judge-evidence", "date", "2026-11-05", "source", "claude", "session", "judge", "cwd", "D:/Git/lct/.ct-verify/run/work/project", "role", "assistant", "text", "평가 결과"));
        assertEquals(LocalDate.of(2026, 11, 4), reports.previousWorkDate(service.time.today()));
    }
    @Test void registeredWorklogsProveWorkAndMergeWithThePlanAndSessionInTheBriefing() {
        LocalDate friday = LocalDate.of(2026, 11, 20), monday = friday.plusDays(3);
        ObjectNode planned = service.task(Json.obj("jiraKey", "CTS-1", "title", "계획에 적은 제목"));
        service.plan(Json.obj("date", friday.toString(), "taskIds", List.of(Json.text(planned, "id"))));
        store.put("workDay", Json.obj("id", "separate-session", "date", friday.toString(), "workId", "session:claude:extra",
                "jiraKey", "CTS-1", "title", "세션에 적은 제목", "outcome", "progress"));
        store.put("jiraWorklog", Json.obj("id", "remote-1", "jiraId", "1", "date", friday.toString(), "jiraKey", "CTS-1", "title", "Jira 제목", "seconds", 3600));
        store.put("jiraWorklog", Json.obj("id", "remote-2", "jiraId", "2", "date", friday.toString(), "jiraKey", "CTS-1", "title", "Jira 제목", "seconds", 1800));
        store.put("issue", Json.obj("id", "WOR-1", "title", "팀 회의"));
        store.put("worklog", Json.obj("id", friday.toString(), "date", friday.toString(), "items", List.of(
                Json.obj("jiraId", "3", "jiraKey", "WOR-1", "state", "posted", "seconds", 3600),
                Json.obj("jiraKey", "CTS-9", "state", "draft", "seconds", 3600))));
        store.put("jiraWorklog", Json.obj("id", "remote-4", "jiraId", "4", "date", monday.toString(), "jiraKey", "CTS-4", "seconds", 3600));

        String text = reports.briefing(monday);
        assertTrue(text.contains("- CTS-1 계획에 적은 제목\n"));
        assertEquals(1, text.lines().filter(line -> line.startsWith("- CTS-1 ")).count());
        assertTrue(text.contains("- WOR-1 팀 회의\n"));
        assertFalse(text.contains("CTS-9"));
        assertFalse(text.contains("CTS-4"));
        ObjectNode work = new WorkLedger(service).reviewRows(friday).getFirst();
        assertTrue(work.path("performed").asBoolean());
        assertEquals(5400, work.path("worklogSeconds").asLong());
        assertEquals("unconfirmed", Json.text(work, "outcome"));
    }
    @Test void worklogOnlyFridayIsSelectedAndCanBeReportedWithOnlyItsIssueKey() {
        LocalDate friday = LocalDate.of(2026, 11, 20), monday = friday.plusDays(3);
        service.activity(Json.obj("date", "2026-11-19", "title", "목요일 작업"));
        store.put("jiraWorklog", Json.obj("id", "remote-1", "jiraId", "1", "date", friday.toString(), "jiraKey", "CTS-1", "seconds", 3600));
        assertEquals(friday, reports.previousWorkDate(monday));
        assertTrue(reports.briefing(monday).contains("- CTS-1\n"));
    }
    private void session(String source, String id, String key) {
        store.put("evidence", Json.obj("id", source + id, "date", "2026-11-05", "source", source, "session", id, "role", "assistant", "text", "긴 대화 원문", "issueKeys", key.isBlank() ? List.of() : List.of(key)));
    }
}

package local.work;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.ScreenshotAnimations;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "work.ui.test", matches = "true")
class WebUiTest {
    Playwright playwright; Browser browser; Page page; ObjectNode state;
    List<JsonNode> removed = new ArrayList<>();
    List<JsonNode> updates = new ArrayList<>(), groupUpdates = new ArrayList<>(), statusUpdates = new ArrayList<>(), planUpdates = new ArrayList<>();
    List<JsonNode> savedWorklogs = new ArrayList<>(); boolean worklogSaveFails;
    List<JsonNode> favoriteUpdates = new ArrayList<>(); int worklogSyncCalls; boolean worklogSyncFails;
    List<ObjectNode> reviewJobs = new ArrayList<>(); List<JsonNode> reviewRequests = new ArrayList<>(), reviewDecisions=new ArrayList<>(); int reviewRefreshes, pendingSaves, reviewStateReads;
    List<String> acceptedFollowups=new ArrayList<>();
    List<JsonNode> workDayUpdates=new ArrayList<>(),addedPastWork=new ArrayList<>(),workLinks=new ArrayList<>(),savedActivities=new ArrayList<>();
    List<ObjectNode> pastWorkCandidates=new ArrayList<>();
    List<String> configuredWorkTypes=Config.DEFAULT_WORK_TYPES;
    Map<String,List<ObjectNode>> otherWorkDays=new HashMap<>();
    List<JsonNode> workspaceUpdates=new ArrayList<>(),referenceUpdates=new ArrayList<>(),calendarSaves=new ArrayList<>(),calendarDeletes=new ArrayList<>();
    boolean calendarSaveFails,calendarReadOnly;
    static final String ORIGIN = "http://127.0.0.1:18765";
    ObjectNode task(String id, String key, String title) { return Json.obj("id", id, "jiraKey", key, "title", title, "status", "todo", "important", false, "urgent", false, "product", "개발", "due", "", "hidden", false, "createdAt", "2026-11-06T00:00:00Z"); }
    @BeforeEach void open() {
        state = Json.obj("date", "2026-11-06", "todayWork", List.of(), "tasks", List.of(task("local", "", "한글 검색 확인"), task("jira:CT-42", "CT-42", "CI 보고서 검토")), "hiddenTasks", List.of(),
                "plan", List.of(task("local", "", "한글 검색 확인")), "planSaved", true, "planSort", "manual", "planVersion", 1,
                "jobs", List.of(), "meetings", List.of(), "yesterdayCompleted", List.of(), "followups", List.of(), "todayGroups", List.of(), "sync", List.of(Json.obj("id","worklogs:2026-11-02","at",Instant.now().toString(),"ok",true)), "dailyNote", "", "dailyDetails", Json.object(), "worklogs", List.of(), "activityGroups", List.of(), "registeredWorklogs", List.of(), "worklogFavorites", List.of(), "recentWorklogIssues", List.of());
        playwright = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        browser = playwright.chromium().launch(); page = browser.newPage(new Browser.NewPageOptions().setViewportSize(1440, 1000));
        page.route("**/*", route -> {
            String path = URI.create(route.request().url()).getPath(); String content = "{}", type = "application/json";
            switch (path) {
                case "/", "/app.js", "/style.css" -> {
                    String resource = path.equals("/") ? "/web/index.html" : "/web" + path;
                    try (InputStream input = WebUiTest.class.getResourceAsStream(resource)) { content = new String(Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8); }
                    catch (Exception e) { throw new RuntimeException(e); }
                    type = path.equals("/") ? "text/html; charset=utf-8" : path.endsWith(".js") ? "text/javascript; charset=utf-8" : "text/css; charset=utf-8";
                }
                case "/api/state" -> content = Json.write(state);
                case "/api/settings" -> content = Json.write(Json.obj("workTypes",configuredWorkTypes,"agentName", "호박", "agentCallName", "호박아", "slackConnected", true, "jiraConfigured", true,"calendarWritable",!calendarReadOnly, "engine", "codex"));
                case "/api/reviews" -> content = Json.write(Json.obj("configured", true, "automatic", true, "jobs", reviewJobs, "warnings", List.of(), "workspaces", List.of("team"), "repositoryCount", 48));
                case "/api/reviews/refresh" -> reviewRefreshes++;
                case "/api/reviews/states" -> reviewStateReads++;
                case "/api/reviews/reviewed" -> {
                    JsonNode payload=Json.read(route.request().postData());reviewDecisions.add(payload);
                    reviewJobs.stream().filter(job->Json.text(job,"id").equals(Json.text(payload,"id"))).forEach(job->{
                        boolean reviewed=payload.path("reviewed").asBoolean();job.put("userReviewed",reviewed);
                        job.put("listGroup",Set.of("MERGED","DECLINED").contains(Json.text(job,"prState"))?"closed":reviewed?"completed":"active");
                    });
                }
                case "/api/reviews/workspace" -> workspaceUpdates.add(Json.read(route.request().postData()));
                case "/api/reviews/repositories" -> referenceUpdates.add(Json.read(route.request().postData()));
                case "/api/reviews/request" -> reviewRequests.add(Json.read(route.request().postData()));
                case "/api/reviews/edit" -> {
                    JsonNode payload = Json.read(route.request().postData());
                    ((ObjectNode) reviewJobs.getFirst().path("findings").get(0)).put("comment", Json.required(payload, "text"));
                }
                case "/api/reviews/save" -> { pendingSaves++; reviewJobs.getFirst().put("status", "saved"); }
                case "/api/tasks/group" -> {
                    JsonNode payload = Json.read(route.request().postData()); groupUpdates.add(payload);
                    for (JsonNode task : state.path("tasks")) for (JsonNode id : payload.path("taskIds")) if (id.asText().equals(Json.text(task, "id"))) {if(payload.has("workGroup"))((ObjectNode)task).set("workGroup",payload.get("workGroup"));if(payload.has("workType"))((ObjectNode)task).set("workType",payload.get("workType"));}
                    refreshPlan(); content = Json.write(Json.obj("count", payload.path("taskIds").size()));
                }
                case "/api/tasks" -> {
                    JsonNode payload = Json.read(route.request().postData()); updates.add(payload);
                    for (JsonNode task : state.path("tasks")) if (Json.text(task, "id").equals(Json.text(payload, "id"))) payload.fields().forEachRemaining(field -> ((ObjectNode) task).set(field.getKey(), field.getValue()));
                    refreshPlan();
                }
                case "/api/jira/issue-search" -> {
                    String query=URI.create(route.request().url()).getQuery();
                    ObjectNode matching=Json.obj("id","CT-99","title","다른 담당자의 Jira 업무","product","개발","due","","status","todo","assignee","다른 담당자");
                    content=Json.write(query.equals("q=CT-42")?List.of(Json.obj("id","CT-42","title","CI 보고서 검토","status","todo"))
                            :query.equals("q=다른 담당자")||query.equals("q=CT-99")?List.of(matching)
                            :query.equals("q=CT2612-427&includeDone=true")?List.of(Json.obj("id","CT2612-427","title","완료된 패키지 테스트","status","done")):List.of());
                }
                case "/api/tasks/transitions" -> content = Json.write(Json.obj("current", Json.obj("jiraStatus", "In Progress"), "transitions", List.of(Json.obj("id", "31", "name", "Complete", "to", Json.obj("name", "Done")))));
                case "/api/tasks/status" -> {
                    JsonNode payload = Json.read(route.request().postData()); statusUpdates.add(payload);
                    for (JsonNode task : state.path("tasks")) if (Json.text(task, "id").equals(Json.text(payload, "id"))) { ((ObjectNode) task).put("status", payload.has("transitionId") ? "done" : Json.text(payload, "status")); ((ObjectNode) task).put("jiraStatus", payload.has("transitionId") ? "Done" : ""); }
                    refreshPlan();
                }
                case "/api/plan" -> {
                    JsonNode payload = Json.read(route.request().postData()); planUpdates.add(payload);
                    ArrayNode plan = Json.MAPPER.createArrayNode(); for (JsonNode id : payload.path("taskIds")) for (JsonNode task : state.path("tasks")) if (id.asText().equals(Json.text(task, "id"))) plan.add(task);
                    state.set("plan", plan); state.put("planSort", Json.text(payload, "sort")); state.put("planVersion", state.path("planVersion").asInt() + 1);
                }
                case "/api/plan/items" -> {
                    JsonNode payload=Json.read(route.request().postData());planUpdates.add(payload);
                    ArrayNode plan=(ArrayNode)state.path("plan");int before=plan.size();
                    for(JsonNode id:payload.path("taskIds")) for(JsonNode task:state.path("tasks")) if(id.asText().equals(Json.text(task,"id")) && plan.findValuesAsText("id").stream().noneMatch(value->value.equals(id.asText()))) plan.add(task);
                    content=Json.write(Json.obj("added",plan.size()-before));
                }
                case "/api/plan/note" -> {
                    JsonNode payload=Json.read(route.request().postData());
                    assertEquals(Json.text(state,"date"),Json.text(payload,"date"));
                    if(!state.has("planNotes"))state.set("planNotes",Json.object());
                    ObjectNode notes=(ObjectNode)state.path("planNotes");
                    String taskId=Json.text(payload,"taskId"), text=Json.text(payload,"text");
                    if(text.isBlank())notes.remove(taskId);else notes.put(taskId,text);
                    content=Json.write(payload);
                }
                case "/api/meetings" -> {
                    JsonNode payload=Json.read(route.request().postData());calendarSaves.add(payload);
                    if(calendarSaveFails){route.fulfill(new Route.FulfillOptions().setStatus(502).setContentType("application/json").setBody(Json.write(Json.obj("error","Google 캘린더 연결 오류"))));return;}
                    String id=Json.text(payload,"id");if(id.isBlank())id="calendar:new";
                    String start=Json.text(payload,"start"),end=Json.text(payload,"end"),date=Json.text(payload,"date");
                    if(payload.path("allDay").asBoolean()){start=date+"T00:00:00+09:00";end=java.time.LocalDate.parse(Json.text(payload,"endDate")).plusDays(1)+"T00:00:00+09:00";}else date=start.substring(0,10);
                    ObjectNode meeting=Json.obj("id",id,"googleEventId","google-event","title",Json.text(payload,"title"),"start",start,"end",end,"date",date,"endDate",payload.path("endDate").asText(date),"allDay",payload.path("allDay").asBoolean(),"etag","v2","calendarUrl","https://calendar.google.com/calendar/event?eid=google-event","source","calendar");
                    ArrayNode meetings=Json.MAPPER.createArrayNode();for(JsonNode row:state.path("meetings"))if(!Json.text(row,"id").equals(id))meetings.add(row);meetings.add(meeting);state.set("meetings",meetings);content=Json.write(meeting);
                }
                case "/api/meetings/delete" -> {JsonNode payload=Json.read(route.request().postData());calendarDeletes.add(payload);ArrayNode remaining=Json.MAPPER.createArrayNode();for(JsonNode row:state.path("meetings"))if(!Json.text(row,"id").equals(Json.text(payload,"id")))remaining.add(row);state.set("meetings",remaining);}
                case "/api/work-links" -> workLinks.add(Json.read(route.request().postData()));
                case "/api/activities" -> savedActivities.add(Json.read(route.request().postData()));
                case "/api/work-days/candidates" -> content=Json.write(pastWorkCandidates);
                case "/api/work-days/add" -> {
                    JsonNode body=Json.read(route.request().postData());addedPastWork.add(body);
                    ObjectNode source=pastWorkCandidates.stream().filter(row->Json.text(row,"workId").equals(Json.text(body,"workId"))).findFirst().orElse(null);
                    if(source==null)for(JsonNode task:state.path("tasks"))if(Json.text(task,"id").equals(Json.text(body,"taskId")))source=Json.obj("workId",Json.text(task,"id"),"taskId",Json.text(task,"id"),"title",Json.text(task,"title"),"jiraKey",Json.text(task,"jiraKey"));
                    if(source==null){String key=Json.text(body,"jiraKey");source=Json.obj("workId",key.isBlank()?"activity:manual":"jira:"+key,"title",Json.text(body,"title"),"jiraKey",key);}
                    ObjectNode row=source.deepCopy();row.put("date",Json.text(body,"date")).put("outcome",Json.text(body,"outcome")).put("confirmed",true).put("observed",true);
                    String field=Json.text(body,"date").equals(Json.text(state,"date"))?"todayWork":"previousWork";if(!state.has(field))state.set(field,Json.MAPPER.createArrayNode());((ArrayNode)state.path(field)).add(row);
                }
                case "/api/work-days" -> {
                    if(route.request().method().equals("GET")) content=Json.write(fixtureWorkDay(URI.create(route.request().url()).getQuery().replace("date=","")));
                    else {
                        JsonNode body=Json.read(route.request().postData());workDayUpdates.add(body);
                        String day=Json.text(body,"date"),workId=Json.text(body,"workId"),outcome=Json.text(body,"outcome");
                        for(JsonNode record:fixtureWorkDay(day))if(workId.equals(Json.text(record,"workId"))){
                            ObjectNode row=(ObjectNode)record;
                            if(body.has("outcome"))row.put("outcome",outcome);
                            if(body.has("shareNote"))row.put("shareNote",Json.text(body,"shareNote"));
                        }
                        if(body.has("outcome"))for(JsonNode row:state.path("worklogCandidates"))if(day.equals(Json.text(row,"date"))&&workId.equals(Json.text(row,"workId")))((ObjectNode)row).put("outcome",outcome);
                    }
                }
                case "/api/followups/dismiss" -> {
                    JsonNode body=Json.read(route.request().postData());
                    String id=Json.required(body,"id");
                    for(JsonNode item:state.path("boardProposals"))if(id.equals(Json.text(item,"id")))((ObjectNode)item).put("dismissed",body.path("dismissed").asBoolean(true));
                    List<JsonNode> visible=new ArrayList<>();
                    for(JsonNode item:state.path("boardProposals"))if(!item.path("dismissed").asBoolean())visible.add(item);
                    state.set("boardFollowups",Json.MAPPER.valueToTree(visible));
                    for(JsonNode pr:state.path("draftDigest").path("prs"))for(JsonNode proposal:pr.path("suggestions"))if(id.equals(Json.text(proposal,"id")))((ObjectNode)proposal).put("dismissed",body.path("dismissed").asBoolean(true));
                }
                case "/api/followups/accept" -> {
                    String id=Json.required(Json.read(route.request().postData()),"id");acceptedFollowups.add(id);
                    ObjectNode accepted=task("accepted","","Draft PR 검토");((ArrayNode)state.path("tasks")).add(accepted);((ArrayNode)state.path("plan")).add(accepted);
                    for(JsonNode row:state.path("draftDigest").path("prs")) {
                        if(id.equals(Json.text(row.path("reviewSuggestion"),"id")))((ObjectNode)row.path("reviewSuggestion")).put("acceptedTaskId","accepted");
                        for(JsonNode suggestion:row.path("suggestions"))if(id.equals(Json.text(suggestion,"id")))((ObjectNode)suggestion).put("acceptedTaskId","accepted");
                    }
                }
                case "/api/draft-results/reviewed" -> {
                    JsonNode input=Json.read(route.request().postData());
                    for(JsonNode row:state.path("draftDigest").path("prs"))if(Json.text(row,"id").equals(Json.text(input,"id")))((ObjectNode)row).put("reviewed",input.path("reviewed").asBoolean());
                }
                case "/api/worklogs" -> {
                    JsonNode payload = Json.read(route.request().postData()); savedWorklogs.add(payload);
                    if (worklogSaveFails) { route.fulfill(new Route.FulfillOptions().setStatus(503).setContentType("application/json").setBody("{\"error\":\"저장 연결 오류\"}")); return; }
                    ArrayNode items = Json.MAPPER.createArrayNode(); long seconds = 0;
                    for (JsonNode item : payload.path("items")) {
                        String duration = Json.text(item, "duration"); int value = duration.isBlank() ? 0 : WorkDuration.seconds(duration); seconds += value;
                        items.add(Json.obj("jiraKey", Json.text(item, "jiraKey"), "seconds", value, "comment", Json.text(item, "comment"), "workId", Json.text(item,"workId"), "taskId", Json.text(item,"taskId"), "title", Json.text(item,"title"), "marker", "saved-" + Json.text(item, "jiraKey"), "state", "draft"));
                    }
                    ArrayNode days = Json.MAPPER.createArrayNode(); for (JsonNode day : state.path("worklogs")) if (!Json.text(day, "date").equals(Json.text(payload, "date"))) days.add(day);
                    ObjectNode saved = Json.obj("date", Json.text(payload, "date"), "items", items, "totalSeconds", seconds); days.add(saved); state.set("worklogs", days); content = Json.write(saved);
                }
                case "/api/worklogs/sync" -> {
                    worklogSyncCalls++;
                    if(worklogSyncFails){route.fulfill(new Route.FulfillOptions().setStatus(502).setContentType("application/json").setBody("{\"error\":\"Jira 연결 오류\"}"));return;}
                    state.set("sync",Json.MAPPER.valueToTree(List.of(Json.obj("id","worklogs:2026-11-02","at",Instant.now().toString(),"ok",true))));
                    content=Json.write(Json.obj("count",state.path("registeredWorklogs").size()));
                }
                case "/api/worklogs/favorite" -> {
                    JsonNode payload=Json.read(route.request().postData());favoriteUpdates.add(payload);
                    ArrayNode favorites=Json.MAPPER.createArrayNode();String key=Json.text(payload,"jiraKey");
                    for(JsonNode row:state.path("worklogFavorites"))if(!Json.text(row,"jiraKey").equals(key))favorites.add(row);
                    if(payload.path("favorite").asBoolean(true))favorites.add(Json.obj("jiraKey",key,"title","주간 회의"));state.set("worklogFavorites",favorites);
                }
                case "/api/tasks/remove" -> {
                    JsonNode payload = Json.read(route.request().postData()); removed.add(payload);
                    ArrayNode tasks = Json.MAPPER.createArrayNode(); ArrayNode hidden = (ArrayNode) state.path("hiddenTasks");
                    int deleted = 0, count = 0;
                    for (JsonNode task : state.path("tasks")) {
                        boolean selected = false; for (JsonNode id : payload.path("taskIds")) if (id.asText().equals(Json.text(task, "id"))) selected = true;
                        if (!selected) tasks.add(task);
                        else if (Json.text(task, "jiraKey").isBlank()) deleted++;
                        else { ((ObjectNode) task).put("hidden", true); hidden.add(task); count++; }
                    }
                    state.set("tasks", tasks); content = Json.write(Json.obj("deleted", deleted, "hidden", count));
                }
                case "/api/report" -> content = Json.write(Json.obj("text", "2026-11-06 데일리 브리핑\n진행한 일 (2026-11-05 목요일)\n- 보고서 오류 확인\n오늘 할 일\n- CI 보고서 검토"));
            }
            route.fulfill(new Route.FulfillOptions().setContentType(type).setBody(content));
        });
        page.navigate(ORIGIN); page.getByRole(AriaRole.HEADING, new Page.GetByRoleOptions().setName("오늘 할 일").setExact(true)).waitFor();
    }
    @AfterEach void close() { if (browser != null) browser.close(); if (playwright != null) playwright.close(); }
    @Test void bothChatViewsRenderSavedAndNewMarkdownWithIndependentlyScrollableTables() throws Exception {
        String markdown = """
                ## 업무 통계

                - **등록 시간** 확인

                | 업무 | 시간 | 제품 | 이슈 | 문의 | 검토 | 결과 | 비고 |
                | --- | ---: | --- | --- | --- | --- | --- | --- |
                | %s | 2h | 개발 | CT-42 | 1건 | 완료 | 확인 | 없음 |

                <script>window.chatMarkupExecuted = true</script>
                """.formatted("줄바꿈을 확인할 긴 이슈 이름 ".repeat(8));
        var saved = ChatMarkdown.history(List.of(
                Json.obj("role","user","text","**통계 확인**"),
                Json.obj("role","assistant","text",markdown)));
        var answer = ChatMarkdown.reply(Json.obj("text",markdown));
        var team = Json.obj("weekFrom","2026-11-02","weekTo","2026-11-06",
                "members",List.of(Json.obj("id","first","name","김 팀원")),"snapshots",List.of(),"observations",List.of());
        page.route("**/api/messages",route->route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(saved))));
        page.route("**/api/chat",route->route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(answer))));
        page.route("**/api/team",route->route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(team))));
        page.route("**/api/team/chat*",route->{
            Object response=route.request().method().equals("GET")?saved:answer;
            route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(response)));
        });

        page.locator("#toggle-chat").click();
        Locator general=page.locator("#messages");
        general.locator("table").waitFor();
        assertEquals("**통계 확인**",general.locator(".user .message-body").innerText());
        assertEquals("등록 시간",general.locator(".message-body li strong").innerText());
        page.locator("#chat-text").fill("통계를 다시 확인해 줘.");
        page.locator("#chat-form button[type='submit']").click();
        page.waitForCondition(()->general.locator("table").count()==2);

        page.locator("[data-view='team']").click();
        Locator statistics=page.locator("#team-chat-history");
        statistics.locator("table").waitFor();
        assertEquals("업무 통계",statistics.locator(".message-body h2").innerText());
        page.locator("#team-chat-text").fill("팀원 통계를 확인해 줘.");
        page.locator("#team-chat-form button[type='submit']").click();
        page.waitForCondition(()->statistics.locator("table").count()==2);

        page.setViewportSize(390,844);
        for(Locator history:List.of(general,statistics)){
            Locator scroll=history.locator(".message-table-scroll").last();
            assertEquals("0",scroll.getAttribute("tabindex"));
            assertTrue((Boolean)scroll.evaluate("el=>el.scrollWidth>el.clientWidth"));
            assertTrue((Boolean)scroll.locator("td").first().evaluate(
                    "el=>{const range=document.createRange();range.selectNodeContents(el);return range.getClientRects().length>1;}"));
            scroll.evaluate("el=>el.scrollLeft=el.scrollWidth");
            assertTrue(((Number)scroll.evaluate("el=>el.scrollLeft")).intValue()>0);
            assertEquals(0,history.locator(".message-body script").count());
        }
        assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));
        assertFalse((Boolean)page.evaluate("window.chatMarkupExecuted===true"));
        String pictures=System.getProperty("work.ui.screenshots","");
        if(!pictures.isBlank()){
            Path directory=Files.createDirectories(Path.of(pictures));
            statistics.locator(".message-table-scroll").last().evaluate("el=>el.scrollLeft=0");
            page.locator(".team-statistics").screenshot(new Locator.ScreenshotOptions().setPath(directory.resolve("team-markdown-mobile.png")));
        }
    }
    @Test void teamRecordShowsDailyLogsAndRestoresTheSelectedMembersConversation() throws Exception {
        ObjectNode work = Json.obj("id", "CT-42", "title", "보고서 검토", "issueUrl", "https://jira.example.invalid/browse/CT-42",
                "byDay", Map.of("2026-11-02", 5400));
        ObjectNode teamData = Json.obj("weekFrom", "2026-11-02", "weekTo", "2026-11-06",
                "members", List.of(Json.obj("id","first","name","김 팀원"),Json.obj("id","second","name","박 팀원")),
                "observations", List.of(Json.obj("memberId","first","date","2026-11-03","type","관찰","text","검토 내용을 공유함")),
                "snapshots", List.of(Json.obj("memberId", "first", "from","2026-11-02","to","2026-11-05",
                        "byDay", Map.of("2026-11-02", 5400), "loggedSeconds", 5400, "issues", List.of(work))));
        var messages = new HashMap<String, List<ObjectNode>>();
        messages.put("first",new ArrayList<>(List.of(Json.obj("role","assistant","text","이전 주간 답변"))));
        messages.put("second",new ArrayList<>());
        List<JsonNode> submissions = new ArrayList<>();
        page.route("**/api/team", route -> route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(teamData))));
        page.route("**/api/team/chat*", route -> {
            String body;
            if (route.request().method().equals("POST")) {
                JsonNode request = Json.read(route.request().postData());
                submissions.add(request);
                var history = messages.get(Json.required(request,"memberId"));
                history.add(Json.obj("role","user","text",Json.required(request,"text")));
                history.add(Json.obj("role","assistant","text","등록 시간은 1.5시간입니다."));
                body = Json.write(history.getLast());
            } else {
                String id = URI.create(route.request().url()).getQuery().substring("memberId=".length());
                body = Json.write(messages.get(id));
            }
            route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(body));
        });
        page.locator("[data-view='team']").click();
        page.getByRole(AriaRole.HEADING,new Page.GetByRoleOptions().setName("팀원 기록").setExact(true)).waitFor();
        page.getByText("이전 주간 답변").waitFor();
        assertEquals(5,page.locator(".team-day").count());
        assertEquals(3,page.getByText("등록 기록 없음",new Page.GetByTextOptions().setExact(true)).count());
        assertEquals(1,page.getByText("아직 Jira에서 가져오지 않음",new Page.GetByTextOptions().setExact(true)).count());
        Locator details = page.locator(".team-day-issues");
        assertFalse(details.isVisible());
        page.locator(".team-day summary").click();
        assertEquals("https://jira.example.invalid/browse/CT-42",details.locator("a").getAttribute("href"));
        assertTrue(details.innerText().contains("1.5시간"));
        page.locator("#team-chat-text").fill("등록 시간을 다시 알려줘.");
        page.locator("#team-chat-form button").click();
        page.getByText("등록 시간은 1.5시간입니다.").waitFor();
        assertEquals("first",Json.text(submissions.getFirst(),"memberId"));
        assertFalse(page.locator("#chat-body").isVisible());
        page.locator("[data-member='second']").click();
        page.getByText("아직 통계 대화가 없습니다.").waitFor();
        assertTrue(page.locator("#team-chat-history .message").count()==0);
        page.reload();
        page.locator("[data-view='team']").click();
        page.getByText("등록 시간은 1.5시간입니다.").waitFor();
        String screenshots=System.getProperty("work.ui.screenshots","");
        for (int width : List.of(1440,390)) {
            page.setViewportSize(width,width==390?844:1000);
            assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));
            if (!screenshots.isBlank()) {
                Path directory=Files.createDirectories(Path.of(screenshots));
                page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("team-record-"+width+".png")).setFullPage(true));
            }
        }
    }
    @Test void todayTaskSharingNoteCanBeWrittenEditedAndCleared() {
        Locator action = page.locator("[data-plan-note='local']");
        assertEquals(0,page.locator("[data-open='daily']").count());
        action.click();
        Locator note = page.locator("#plan-note-text");
        note.fill("샘플 분석 완료\n실행 권한 확인 요청");
        page.locator("#plan-note-form [type='submit']").click();
        Locator preview = page.locator("[data-today-id='local'] .today-sharing p");
        preview.waitFor();
        assertEquals("샘플 분석 완료\n실행 권한 확인 요청",preview.textContent());
        page.reload();
        action.click();
        assertEquals("샘플 분석 완료\n실행 권한 확인 요청",note.inputValue());
        note.fill("");
        page.locator("#plan-note-form [type='submit']").click();
        page.waitForCondition(()->!preview.isVisible()&&action.textContent().equals("공유 메모 작성"));
    }
    @Test void carryoverAndRecentWorkShareOneCandidateGroup() {
        state.set("carryover",Json.MAPPER.valueToTree(List.of(Json.obj("taskId","local","title","이전 업무","date","2026-11-05","reason","이전 계획의 남은 업무"))));
        state.set("todayGroups",Json.MAPPER.valueToTree(List.of(Json.obj("id","recent","title","최근 진행 작업","description","최근에 진행한 업무","tasks",List.of()))));
        page.reload();
        assertEquals(4,page.locator("[data-board-group]").count());
        assertEquals("true",page.locator("[data-board-group='recent']").getAttribute("aria-pressed"));
        assertTrue(page.locator(".board-candidate").textContent().contains("이전 계획의 남은 업무"));
    }
    void refreshPlan() {
        ArrayNode plan = Json.MAPPER.createArrayNode();
        for (JsonNode old : state.path("plan")) for (JsonNode task : state.path("tasks")) if (Json.text(old, "id").equals(Json.text(task, "id"))) plan.add(task);
        state.set("plan", plan);
    }
    @Test void replyAssessmentShowsCheckedEvidenceWithoutDraftControls() {
        reviewJobs.add(Json.obj("id","assessment","kind","reply","replyKind","fact","status","ready","title","댓글 확인",
                "url","https://bitbucket.org/team/repo/pull-requests/105","sourceCommit","head","replyAssessment",
                Json.obj("confirmed","호출부가 값을 반환합니다.","evidence",List.of(Json.obj("path","caller.go","line",12,"quote","return result")),
                        "missing",List.of("호출자가 실패를 처리하는 방식 확인"))));
        page.locator("[data-view='reviews']").click();
        Locator card = page.locator("[data-review-id='assessment']");
        card.getByRole(AriaRole.HEADING,new Locator.GetByRoleOptions().setName("확인한 내용")).waitFor();
        assertTrue(card.getByText("호출부가 값을 반환합니다.").isVisible());
        assertTrue(card.getByText("caller.go:12").isVisible());
        assertTrue(card.getByText("호출자가 실패를 처리하는 방식 확인").isVisible());
        assertEquals(0,card.locator("[data-save-review], [data-edit-review]").count());
    }
    void structuredTasks() {
        ObjectNode first = task("jira:CT-41", "CT-41", "출력 구조 정리").put("workGroup", "CI 리포트 개선").put("status", "done");
        ObjectNode second = task("jira:CT-42", "CT-42", "결과 화면 구현").put("workGroup", "CI 리포트 개선").put("status", "in-progress"); second.set("predecessorIds", Json.MAPPER.valueToTree(List.of("jira:CT-41")));
        ObjectNode third = task("jira:CT-43", "CT-43", "통합 검증").put("workGroup", "CI 리포트 개선"); third.set("predecessorIds", Json.MAPPER.valueToTree(List.of("jira:CT-42")));
        ObjectNode local = task("local", "", "팀 회의 준비").put("workGroup", "팀 운영");
        state.set("tasks", Json.MAPPER.valueToTree(List.of(third, second, first, local, task("other", "", "워크로그 정리"))));
        state.set("plan", Json.MAPPER.valueToTree(List.of(second, local)));
        page.reload(); page.locator("#today-list [data-today-id='jira:CT-42']").waitFor();
    }
    @Test void returningToOpenTabLoadsNewKoreanDateAndRenewsLocalSession() {
        page.clock().setFixedTime("2026-11-06T23:59:00+09:00");
        page.locator("#toggle-chat").click();
        page.locator("#chat-text").fill("아직 보내지 않은 요청");
        page.locator("#chat-text").blur();
        state.put("date", "2026-11-07");
        state.set("plan", Json.MAPPER.valueToTree(List.of(task("jira:CT-42", "CT-42", "새 날짜의 할 일"))));
        List<String> requests = new ArrayList<>();
        page.route("**/api/state", route -> {
            requests.add("state");
            if (requests.size() == 1) route.fulfill(new Route.FulfillOptions().setStatus(401).setContentType("application/json").setBody("{\"error\":\"업무 관리 화면을 다시 열어 주세요.\"}"));
            else route.fallback();
        });
        page.route(ORIGIN + "/", route -> { requests.add("home"); route.fallback(); });
        page.clock().setFixedTime("2026-11-07T08:00:00+09:00");
        page.evaluate("window.dispatchEvent(new Event('focus'))");
        page.locator("#today-list").getByText("새 날짜의 할 일").waitFor();
        assertEquals("2026-11-07", page.locator("#selected-date").inputValue());
        assertEquals("아직 보내지 않은 요청", page.locator("#chat-text").inputValue());
        assertEquals(List.of("state", "home", "state"), requests);
    }
    @Test void rolloverWaitsForUnsubmittedTodayTask() {
        page.clock().install(new Clock.InstallOptions().setTime("2026-11-06T23:59:45+09:00"));
        Locator title = page.locator("#quick-task-title");
        title.fill("아직 추가하지 않은 업무");
        title.blur();
        state.put("date", "2026-11-07");
        page.clock().fastForward(30_000);
        assertEquals("2026-11-06", page.locator("#selected-date").inputValue());
        assertEquals("아직 추가하지 않은 업무", title.inputValue());
        title.fill("");
        title.blur();
        page.clock().fastForward(30_000);
        page.waitForCondition(() -> page.locator("#selected-date").inputValue().equals("2026-11-07"));
    }
    @Test void rolloverKeepsAnExplicitlySelectedPastDate() {
        page.clock().setFixedTime("2026-11-06T23:59:00+09:00");
        List<String> requestedDates = new ArrayList<>();
        page.route("**/api/state**", route -> {
            String query=URI.create(route.request().url()).getQuery();
            String date=query==null?"2026-11-07":query.substring("date=".length());
            requestedDates.add(date);
            route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(state.deepCopy().put("date",date))));
        });
        page.locator("#selected-date").fill("2026-11-05");
        page.waitForCondition(() -> page.locator("#date-label").textContent().contains("11월 5일"));
        page.locator("#selected-date").blur();
        page.clock().setFixedTime("2026-11-07T08:00:00+09:00");
        page.evaluate("refreshPage()");
        assertEquals("2026-11-05", page.locator("#selected-date").inputValue());
        assertEquals(List.of("2026-11-05", "2026-11-05"), requestedDates);
    }
    @Test void koreanCompositionKeepsOriginalInputAndFiltersAfterCommit() {
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator("#task-search").focus();
        page.evaluate("""
            () => {const field=document.querySelector('#task-search');window.originalSearch=field;field.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}));field.value='ㅎ';field.dispatchEvent(new InputEvent('input',{bubbles:true,isComposing:true,inputType:'insertCompositionText'}));}
            """);
        assertTrue((Boolean) page.evaluate("window.originalSearch.isConnected && window.originalSearch===document.activeElement"), "한글 조합 중 입력란이 교체되면 안 됩니다.");
        page.evaluate("""
            () => {const field=window.originalSearch;field.value='한글';field.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:'한글'}));field.dispatchEvent(new InputEvent('input',{bubbles:true,isComposing:false}));}
            """);
        assertEquals("한글", page.locator("#task-search").inputValue());
        assertEquals(1, page.locator("#all-task-list .selectable-task").count());
        assertTrue(page.locator("#all-task-list").innerText().contains("한글 검색 확인"));
        assertTrue((Boolean) page.evaluate("window.originalSearch===document.activeElement"));
    }
    @Test void localAndJiraRowsExposeDeleteAndHideAndBulkActionExplainsBoth() {
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator(".task-menu").first().locator("summary").click();
        assertEquals("삭제", page.locator("[data-hide-task='local']").innerText());
        page.keyboard().press("Escape");
        assertFalse(page.locator("[data-hide-task='local']").isVisible());
        page.locator(".task-menu").nth(1).locator("summary").click();
        assertEquals("숨기기", page.locator("[data-hide-task='jira:CT-42']").innerText());
        page.locator("#select-all-tasks").check();
        assertTrue(page.locator("#bulk-hide").innerText().contains("삭제"));
        page.onDialog(Dialog::accept); page.locator("#bulk-hide").click();
        page.waitForCondition(() -> !removed.isEmpty());
        assertEquals(2, removed.getFirst().path("taskIds").size());
    }
    @Test void cancellingLocalDeletionKeepsTaskAndSendsNoRequest() {
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator(".task-menu").first().locator("summary").click();
        page.onDialog(Dialog::dismiss); page.locator("[data-hide-task='local']").click();
        assertTrue(removed.isEmpty()); assertEquals(1, page.locator("[data-hide-task='local']").count());
    }
    @Test void jiraHideDoesNotAskToDelete() {
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator(".task-menu").nth(1).locator("summary").click();
        page.locator("[data-hide-task='jira:CT-42']").click(); page.waitForCondition(() -> removed.size() == 1);
        assertEquals("jira:CT-42", removed.getFirst().path("taskIds").get(0).asText());
    }
    @Test void groupsShowPrecedenceAndTodayContainsOnlyChosenTasks() {
        structuredTasks();
        assertEquals(2, page.locator("#today-list .today-task").count());
        assertEquals(0, page.locator("#today-list [data-today-id='jira:CT-43']").count());
        page.locator("#group-today").check();
        assertTrue(page.locator("#today-list").innerText().contains("완료 1 / 전체 3 · 오늘 1건"));
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator("[data-filter='all']").click();
        Locator group = page.locator(".work-group").first();
        assertEquals(List.of("jira:CT-41", "jira:CT-42", "jira:CT-43"), group.locator(".task-heading [data-edit-task]").evaluateAll("els=>els.map(e=>e.dataset.editTask)"));
        assertTrue(group.innerText().contains("선행 작업 대기")); assertTrue(group.innerText().contains("선행 완료"));
        group.locator(":scope > summary").click(); assertFalse(group.locator(".work-group-list").isVisible());
    }
    @Test void bulkGroupingAndTaskEditorSendOnlyExplicitStructureChanges() {
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator("#select-all-tasks").check(); page.locator("#bulk-group").click();
        page.locator("#field-workGroup").fill("검색 개선"); page.locator("#group-form [type='submit']").click();
        page.waitForCondition(() -> !groupUpdates.isEmpty() && !page.locator("#modal").isVisible() && page.locator(".work-group-name").count() == 1);
        assertEquals(2, groupUpdates.getFirst().path("taskIds").size());
        page.locator(".task-heading [data-edit-task='local']").click();
        page.locator(".predecessor-picker > summary").click(); page.locator("[name='predecessorIds'][value='jira:CT-42']").check();
        page.locator("#record-form [type='submit']").click(); page.waitForCondition(() -> !updates.isEmpty());
        assertEquals("jira:CT-42", updates.getFirst().path("predecessorIds").get(0).asText());
        assertFalse(updates.getFirst().has("workGroup"), "편집하지 않은 자동/기존 묶음은 덮어쓰지 않습니다.");
        assertTrue(statusUpdates.isEmpty());
    }
    @Test void compactStatusUsesActualJiraTransitionAndUpdatesDependentWaitState() {
        structuredTasks(); page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.locator("[data-open-status='jira:CT-42']").click(); page.locator("#status-choice").selectOption("31");
        page.waitForCondition(() -> !statusUpdates.isEmpty() && !page.locator("#modal").isVisible() && page.locator("#all-task-list [data-open-status='jira:CT-42']").count() == 0);
        assertEquals("31", Json.text(statusUpdates.getFirst(), "transitionId")); assertFalse(statusUpdates.getFirst().has("status"));
        assertFalse(page.locator("#all-task-list .dependency-line").innerText().contains("선행 작업 대기"));
    }
    @Test void todayDefaultsToGlobalOrderWithGroupLabelsAndCrossGroupMovesPersist() throws Exception {
        ObjectNode first=task("first","CT-1","우선 검토"),second=task("second","CT-2","고객 문의"),third=task("third","CT-3","후속 구현");
        first.put("workGroup","CI 개선");second.put("workGroup","고객 지원");third.put("workGroup","CI 개선");
        state.set("tasks",Json.MAPPER.valueToTree(List.of(first,second,third)));state.set("plan",Json.MAPPER.valueToTree(List.of(first,second,third)));page.reload();
        page.locator("[data-today-id='third']").waitFor();assertFalse(page.locator("#group-today").isChecked());
        assertEquals(List.of("first","second","third"),page.locator("#today-list [data-today-id]").evaluateAll("els=>els.map(e=>e.dataset.todayId)"));
        assertTrue(page.locator("[data-today-id='first']").innerText().contains("CI 개선"));assertTrue(page.locator("[data-today-id='second']").innerText().contains("고객 지원"));
        BoundingBox source=page.locator("[data-drag-task='second']").boundingBox(),target=page.locator("[data-today-id='first']").boundingBox();
        page.mouse().move(source.x+source.width/2,source.y+source.height/2);page.mouse().down();page.mouse().move(target.x+60,target.y+2,new Mouse.MoveOptions().setSteps(8));page.mouse().up();
        page.waitForCondition(()->!planUpdates.isEmpty()&&(Boolean)page.evaluate("!savingPlan"));
        assertEquals(List.of("second","first","third"),Json.MAPPER.convertValue(planUpdates.getLast().path("taskIds"),List.class));
        assertEquals("manual",Json.text(planUpdates.getLast(),"sort"));
        page.reload();page.locator("[data-drag-task='first']").waitFor();assertEquals("second",page.locator("#today-list [data-today-id]").first().getAttribute("data-today-id"));
        page.setViewportSize(390,844);page.locator("[data-drag-task='first']").focus();page.keyboard().press("Alt+ArrowUp");page.waitForCondition(()->planUpdates.size()==2&&(Boolean)page.evaluate("!savingPlan"));
        assertEquals("first",planUpdates.getLast().path("taskIds").get(0).asText());
        assertEquals("CI 개선",Json.text(state.path("tasks").get(0),"workGroup"));assertEquals("고객 지원",Json.text(state.path("tasks").get(1),"workGroup"));
        page.locator("#group-today").check();page.locator("[data-drag-task='second']").focus();page.keyboard().press("Alt+ArrowUp");
        page.waitForCondition(()->planUpdates.size()==3&&(Boolean)page.evaluate("!savingPlan"));assertFalse(page.locator("#group-today").isChecked());
        page.locator("#group-today").check();
        source=page.locator("[data-drag-task='second']").boundingBox();target=page.locator("[data-today-id='first']").boundingBox();
        page.mouse().move(source.x+source.width/2,source.y+source.height/2);page.mouse().down();page.mouse().move(target.x+60,target.y+2,new Mouse.MoveOptions().setSteps(8));page.mouse().up();
        page.waitForCondition(()->planUpdates.size()==4&&(Boolean)page.evaluate("!savingPlan"));
        assertFalse(page.locator("#group-today").isChecked());assertEquals("second",planUpdates.getLast().path("taskIds").get(0).asText());
        assertTrue(statusUpdates.isEmpty());assertTrue(updates.isEmpty());
        String screenshots=System.getProperty("work.ui.order.screenshots","");if(!screenshots.isBlank()){Path dir=Files.createDirectories(Path.of(screenshots));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("today-order-mobile.png")).setFullPage(true));page.setViewportSize(1440,1000);page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("today-order-desktop.png")).setFullPage(true));}
    }
    @Test void draggingInsideGroupAndFlatPriorityOrderBothSave() {
        structuredTasks();
        ArrayNode plan = Json.MAPPER.createArrayNode(); for (JsonNode task : state.path("tasks")) if (List.of("jira:CT-42", "jira:CT-43", "local").contains(Json.text(task, "id"))) plan.add(task);
        state.set("plan", plan); page.reload(); page.locator("#group-today").check(); page.locator("#today-list [data-today-id='jira:CT-43']").waitFor();
        BoundingBox source = page.locator("[data-drag-task='jira:CT-42']").boundingBox(); BoundingBox target = page.locator("[data-today-id='jira:CT-43']").boundingBox();
        page.mouse().move(source.x + source.width / 2, source.y + source.height / 2); page.mouse().down(); page.mouse().move(target.x + 40, target.y + 2, new Mouse.MoveOptions().setSteps(8)); page.mouse().up();
        page.waitForCondition(() -> !planUpdates.isEmpty() && (Boolean) page.evaluate("!savingPlan")); assertEquals("jira:CT-42", planUpdates.getFirst().path("taskIds").get(0).asText());
        page.locator("#group-today").uncheck(); page.locator("[data-drag-task='jira:CT-42']").focus(); page.keyboard().press("Alt+ArrowDown");
        page.waitForCondition(() -> planUpdates.size() == 2); assertEquals("jira:CT-43", planUpdates.get(1).path("taskIds").get(0).asText());
    }
    @Test void screenshotsAndResponsiveLayout() throws Exception {
        String output = System.getProperty("work.ui.screenshots", "");
        if (output.isBlank()) return;
        Path directory = Path.of(output); Files.createDirectories(directory);
        structuredTasks();
        page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("work-agent-today.png")).setFullPage(true).setAnimations(ScreenshotAnimations.DISABLED));
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("전체 할 일").setExact(true)).click();
        page.waitForCondition(() -> "page".equals(page.locator("[data-view='plan']").getAttribute("aria-current")));
        page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("work-agent-tasks.png")).setFullPage(true).setAnimations(ScreenshotAnimations.DISABLED));
        page.setViewportSize(390, 844);
        assertTrue((Boolean) page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "모바일 화면이 가로로 넘치면 안 됩니다.");
        page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("work-agent-mobile.png")).setFullPage(true).setAnimations(ScreenshotAnimations.DISABLED));
    }
    @Test void unfinishedWorklogRowsSurviveDayChangesNavigationAndReload() {
        page.locator("[data-view='worklog']").click(); page.locator("#add-worklog").click();
        page.locator(".log-key").fill("WOR-1517"); page.locator(".log-duration").fill("2h");
        page.locator("#add-worklog").click(); page.locator(".log-key").nth(1).fill("WOR-1431");
        page.locator("[data-log-day='2026-11-03']").click(); page.locator("[data-log-day='2026-11-06']").click();
        assertEquals(2, page.locator("#worklog-rows .log-key").count());
        assertEquals("WOR-1517", page.locator(".log-key").first().inputValue()); assertEquals("2h", page.locator(".log-duration").first().inputValue());
        assertEquals("WOR-1431", page.locator(".log-key").nth(1).inputValue()); assertEquals("", page.locator(".log-duration").nth(1).inputValue());
        page.locator("[data-view='today']").click(); page.locator("[data-view='worklog']").click();
        assertEquals(2, page.locator(".log-key").count());
        page.reload(); page.locator("[data-view='worklog']").click();
        assertEquals("WOR-1431", page.locator(".log-key").nth(1).inputValue());
    }
    @Test void invalidTimeShowsAWarningOnlyOnSaveAndKeepsInputsAligned() {
        state.set("worklogCandidates",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","workId","jira:CT-42",
                "jiraKey","CT-42","title","여러 줄로 표시되는 업무 제목과 시간 입력칸 정렬 확인 ".repeat(3)))));
        page.reload(); page.locator("[data-view='worklog']").click();
        page.locator("#add-worklog").click(); page.locator(".log-key").nth(1).fill("WOR-1517"); page.locator(".log-duration").nth(1).fill("1h");
        Locator row=page.locator("#worklog-rows [data-work-id='jira:CT-42']");
        Locator issue=row.locator(".log-key"), time=row.locator(".log-duration"), remove=row.locator("[data-remove-worklog]"), warning=row.locator(".duration-error");
        for(int width:List.of(1440,390)) {
            page.setViewportSize(width,900);
            time.fill("4h");
            assertFalse(warning.isVisible());
            double topBefore=time.boundingBox().y-row.boundingBox().y;
            time.fill("4");
            assertEquals("false",time.getAttribute("aria-invalid"));
            assertFalse(warning.isVisible());
            Locator save=page.locator("#worklog-form [type='submit']");
            assertTrue(save.isEnabled());
            save.click();
            assertEquals("true",time.getAttribute("aria-invalid"));
            assertTrue(warning.isVisible());
            assertTrue((Boolean)time.evaluate("el=>el===document.activeElement"));
            assertTrue(savedWorklogs.isEmpty());
            BoundingBox input=time.boundingBox(), issueInput=issue.boundingBox(), deleteButton=remove.boundingBox(), message=warning.boundingBox();
            assertEquals(topBefore,input.y-row.boundingBox().y,1,"Time input moved when showing its warning at "+width);
            assertEquals(issueInput.y,input.y,1);
            assertEquals(deleteButton.y+deleteButton.height/2,input.y+input.height/2,1);
            assertEquals(input.x,message.x,1);
            assertTrue(message.y>=input.y+input.height);
            assertEquals("13px",warning.evaluate("e=>getComputedStyle(e).fontSize"));
            assertEquals("1h",page.locator("#duration-total").textContent());
            time.fill("4h");
            assertFalse(warning.isVisible());
            assertEquals(topBefore,time.boundingBox().y-row.boundingBox().y,1);
            assertEquals("5h",page.locator("#duration-total").textContent());
        }
        page.locator("#worklog-form [type='submit']").click();
        page.waitForCondition(()->savedWorklogs.size()==1);
    }
    @Test void savedMixedWorklogEnablesPartialPostingAndExplainsHeldItems() {
        state.set("worklogCandidates",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","workId","ready","title","연결된 업무","jiraKey","CT-42"),Json.obj("date","2026-11-06","workId","held","title","이슈 없는 업무","jiraKey",""))));
        page.reload();page.locator("[data-view='worklog']").click();
        page.locator(".log-duration").nth(0).fill("7h");page.locator(".log-duration").nth(1).fill("1h");
        assertTrue(page.locator("#post-worklog").isDisabled());
        page.locator("#worklog-form [type=submit]").click();
        page.waitForCondition(()->page.locator("#post-worklog").isEnabled());
        assertEquals("Jira에 등록 (1건)",page.locator("#post-worklog").textContent());
        assertTrue(page.locator("#worklog-post-hint").textContent().contains("1건은 초안으로 남습니다"));
    }
    @Test void worklogListSavesWithoutTimeAndCanBeRestoredFromServer() {
        page.locator("[data-view='worklog']").click(); page.locator("#add-worklog").click(); page.locator(".log-key").fill("WOR-1517");
        page.locator("#worklog-form [type='submit']").click();
        page.waitForCondition(() -> !savedWorklogs.isEmpty() && page.locator("#worklog-save-state").textContent().equals("저장된 초안"));
        assertEquals("", Json.text(savedWorklogs.getFirst().path("items").get(0), "duration"));
        assertTrue(page.locator("#post-worklog").isDisabled());
        assertNull(page.evaluate("localStorage.getItem('work-agent.worklog-editor:2026-11-06')"));
        page.reload(); page.locator("[data-view='worklog']").click(); assertEquals("WOR-1517", page.locator(".log-key").inputValue());
        assertEquals("", page.locator(".log-duration").inputValue());
    }
    @Test void plannedWorklogRowsAllowEditingOutcomesWithoutChangingTypedTimeOrJira() throws Exception {
        String today = "2026-11-06";
        state.set("worklogCandidates",Json.MAPPER.valueToTree(List.of(
                Json.obj("date",today,"workId","evidence","title","세션이 연결된 업무","jiraKey","CT-42","outcome","unconfirmed","inFinalPlan",true,"performed",true,"observed",true),
                Json.obj("date",today,"workId","planned","title","회의 준비","jiraKey","","outcome","unconfirmed","inFinalPlan",true,"performed",false),
                Json.obj("date",today,"workId","registered","title","검토 요청 확인","jiraKey","CT-1","outcome","unconfirmed","performed",true),
                Json.obj("date",today,"workId","deferred","title","계획 밖 보류 업무","outcome","deferred","performed",false,"confirmed",true),
                Json.obj("date","2026-11-05","workId","previous","title","이전 근무일 계획","outcome","unconfirmed","inFinalPlan",true,"performed",false))));
        state.set("registeredWorklogs",Json.MAPPER.valueToTree(List.of(
                Json.obj("date",today,"jiraKey","CT-1","title","검토 요청 확인","seconds",1800,"source","jira","confirmed",true))));
        page.reload();page.locator("[data-view='worklog']").click();
        Locator worklog=page.locator("#worklog-rows"), observed=worklog.locator("[data-work-id='evidence']");
        assertEquals(2,worklog.locator(".worklog-input-row").count());
        assertTrue(observed.innerText().contains("작업 근거 있음"));
        assertEquals("unconfirmed",observed.locator("select").inputValue());
        Locator planned=worklog.locator("[data-work-id='planned']");
        assertEquals("unconfirmed",planned.locator("select").inputValue());
        assertEquals("",planned.locator(".log-duration").inputValue());
        planned.locator("select").selectOption("progress");
        page.waitForCondition(()->workDayUpdates.size()==1 && !planned.locator("select").isDisabled());
        assertEquals(today,Json.text(workDayUpdates.getFirst(),"date"));
        assertEquals("새 목록",page.locator("#worklog-save-state").innerText());
        assertTrue(savedWorklogs.isEmpty());
        observed.locator(".log-duration").fill("2h");
        page.locator(".registered-log select").selectOption("done");
        page.waitForCondition(()->workDayUpdates.size()==2 && !page.locator(".registered-log select").isDisabled());
        assertEquals("2h",observed.locator(".log-duration").inputValue());
        assertEquals("done",page.locator(".registered-log select").inputValue());
        assertTrue(statusUpdates.isEmpty());
        page.locator("[data-log-day='2026-11-05']").click();
        Locator previous=worklog.locator("[data-work-id='previous'] select");
        previous.selectOption("not-started");
        page.waitForCondition(()->workDayUpdates.size()==3 && !previous.isDisabled());
        assertEquals("2026-11-05",Json.text(workDayUpdates.getLast(),"date"));
        page.locator("[data-log-day='2026-11-06']").click();
        assertEquals("2h",observed.locator(".log-duration").inputValue());
        assertEquals("progress",planned.locator("select").inputValue());
        page.setViewportSize(390,844);
        assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));
        String screenshots=System.getProperty("work.ui.worklog.screenshots","");
        if(!screenshots.isBlank()){
            Path directory=Files.createDirectories(Path.of(screenshots));
            page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("worklog-outcomes-mobile.png")).setFullPage(true));
        }
    }
    @Test void failedWorklogSaveKeepsUnfinishedInputs() {
        worklogSaveFails = true;
        page.locator("[data-view='worklog']").click(); page.locator("#add-worklog").click(); page.locator(".log-key").fill("WOR-1431");
        page.locator("#worklog-form [type='submit']").click(); page.locator("#notice").filter(new Locator.FilterOptions().setHasText("저장 연결 오류")).waitFor();
        page.reload(); page.locator("[data-view='worklog']").click(); assertEquals("WOR-1431", page.locator(".log-key").inputValue());
    }
    @Test void serverPostedRecordReplacesStaleLocalEdit() {
        ObjectNode item = Json.obj("jiraKey", "CT-42", "seconds", 3600, "comment", "검토", "marker", "same-record", "state", "draft");
        state.set("worklogs", Json.MAPPER.valueToTree(List.of(Json.obj("date", "2026-11-06", "items", List.of(item)))));
        page.reload(); page.locator("[data-view='worklog']").click(); page.locator(".log-duration").fill("2h");
        ((ObjectNode) state.path("worklogs").get(0).path("items").get(0)).put("state", "posted");
        page.reload(); page.locator("[data-view='worklog']").click();
        assertEquals("1h", page.locator(".log-duration").inputValue()); assertTrue(page.locator(".log-duration").isDisabled());assertFalse(page.locator(".worklog-input-row[data-state='posted']").isVisible());
    }
    @Test void boardDragAndBlankDayAddUseTheTargetDate() {
        String from=Json.text(state,"date"),to="2026-11-09";
        ObjectNode card=Json.obj("id","local","title","이동할 업무","planned",true,"canCopy",true,"movable",true,"outcome","unconfirmed");
        state.set("board",Json.MAPPER.valueToTree(List.of(
                Json.obj("date",from,"editable",true,"version",2,"cards",List.of(card)),
                Json.obj("date",to,"editable",true,"version",3,"cards",List.of()))));
        List<JsonNode> placements=new ArrayList<>();
        page.route("**/api/plan/board",route->{
            placements.add(Json.read(route.request().postData()));
            route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("{\"action\":\"copy\"}"));
        });
        page.reload();
        Locator destination=page.locator("[data-board-day='"+to+"']");
        page.keyboard().down("Control");
        page.locator("[data-board-card='local']").dragTo(destination);
        page.keyboard().up("Control");
        page.waitForCondition(()->placements.size()==1);
        assertTrue(placements.getFirst().path("copy").asBoolean());
        assertEquals(from,Json.text(placements.getFirst(),"from"));
        assertEquals(to,Json.text(placements.getFirst(),"to"));
        assertEquals(3,placements.getFirst().path("toVersion").asInt());
        destination.locator(".plan-board-add").click();
        page.locator("#board-task-title").fill("직접 적은 업무");
        page.locator("#board-new-task [type=submit]").click();
        page.waitForCondition(()->updates.size()==1);
        assertEquals(to,Json.text(updates.getFirst(),"date"));
        assertEquals("직접 적은 업무",Json.text(updates.getFirst(),"title"));
        destination.locator(".plan-board-add").click();
        page.locator("#today-existing-task-search").fill("CT-99");
        page.locator("[data-choice='remote:CT-99']").click();
        assertEquals("CT-99 추가",page.locator("[data-picked-label]").textContent());
        page.locator("[data-picked-label]").click();
        page.waitForCondition(()->updates.size()==2);
        assertEquals(to,Json.text(updates.getLast(),"date"));
        assertEquals("CT-99",Json.text(updates.getLast(),"jiraKey"));
    }
    @Test void boardWeekNavigationAndCandidateDropDoNotChangeBriefingDate() {
        String today=Json.text(state,"date"),future="2026-11-09";
        ObjectNode current=state.deepCopy(),next=state.deepCopy(),last=state.deepCopy();
        current.put("boardWeek","2026-11-02").set("board",Json.MAPPER.valueToTree(List.of(Json.obj("date",today,"editable",true,"cards",List.of()))));
        last.put("boardWeek","2026-10-26").set("board",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-10-26","editable",false,"cards",List.of()))));
        next.put("boardWeek",future).set("board",Json.MAPPER.valueToTree(List.of(Json.obj("date",future,"editable",true,"cards",List.of()))));
        next.set("boardFollowups",Json.MAPPER.valueToTree(List.of(Json.obj("id","candidate","title","후속 확인","reason","PR의 근거"))));
        page.route("**/api/state**",route->{
            String url=route.request().url();
            ObjectNode active=url.contains("boardDate="+future)?next:url.contains("boardDate=2026-10-26")?last:current;
            route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(Json.write(active)));
        });
        List<JsonNode> placements=new ArrayList<>();
        page.route("**/api/plan/board/candidate",route->{
            placements.add(Json.read(route.request().postData()));
            route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("{}"));
        });
        page.reload();page.locator("[data-board-week='-7']").click();page.locator("[data-board-day='2026-10-26']").waitFor();
        page.locator("[data-board-week='current']").click();page.locator("[data-board-day='"+today+"']").waitFor();
        page.locator("[data-board-week='7']").click();Locator target=page.locator("[data-board-day='"+future+"']");target.waitFor();
        page.locator("[data-board-group='followup']").click();
        page.locator(".board-candidate-grip[data-board-candidate='candidate']").dragTo(target);
        page.waitForCondition(()->placements.size()==1);
        assertEquals("candidate",Json.text(placements.getFirst(),"proposalId"));
        assertEquals(future,Json.text(placements.getFirst(),"date"));
        page.waitForRequest(r->r.url().contains("kind=briefing")&&r.url().contains("date="+today),()->page.locator("[data-report='briefing']").click());
        assertEquals(0,page.locator("[data-report='daily']").count());
    }
    @Test void boardEditorSavesDateSpecificMemoAndOutcomeSeparatelyFromJira() {
        String date="2026-11-05",id="jira:CT-42";
        state.put("previousWorkDate",date);
        ObjectNode card=task(id,"CT-42","보고서 검토").put("planned",true).put("workId",id).put("taskId",id).put("recorded",true).put("outcome","progress").put("workNote","이전 메모");
        state.set("board",Json.MAPPER.valueToTree(List.of(Json.obj("date",date,"editable",false,"canRecord",true,"cards",List.of(card)))));
        page.reload();page.locator("[data-board-open='"+id+"']").click();
        assertEquals("이전 메모",page.locator("#board-work-note").inputValue());
        page.locator("#board-work-note").fill("검토 결과 공유");
        page.locator("#board-outcome").selectOption("done");
        page.locator("#board-work-form [type=submit]").click();
        page.waitForCondition(()->workDayUpdates.size()==1&&!page.locator("#modal").isVisible());
        assertEquals(date,Json.text(workDayUpdates.getFirst(),"date"));
        assertEquals("done",Json.text(workDayUpdates.getFirst(),"outcome"));
        assertEquals("검토 결과 공유",Json.text(workDayUpdates.getFirst(),"shareNote"));
        assertTrue(statusUpdates.isEmpty());
        page.locator("[data-board-open='"+id+"']").click();
        page.locator(".board-editor-section>details>summary").click();
        page.locator("#field-workGroup").fill("보고서 묶음");
        page.locator("#board-structure-form .predecessor-picker>summary").click();
        page.locator("#board-structure-form input[name=predecessorIds][value=local]").check();
        page.locator("#board-structure-form [type=submit]").click();
        page.waitForCondition(()->updates.size()==1&&!page.locator("#modal").isVisible());
        assertEquals("보고서 묶음",Json.text(updates.getFirst(),"workGroup"));
        assertEquals("local",updates.getFirst().path("predecessorIds").get(0).asText());
        page.locator("[data-board-open='"+id+"']").click();
        page.locator("#board-card-editor [data-open-status]").click();
        page.locator("#status-choice").selectOption("31");
        page.waitForCondition(()->statusUpdates.size()==1);
        assertEquals("31",Json.text(statusUpdates.getFirst(),"transitionId"));
    }
    @Test void exactIssueQueryNeverSelectsAKeyWithTheSamePrefix() {
        ((ArrayNode)state.path("tasks")).add(task("similar","CT-980","비슷한 이슈 번호"));
        page.reload();page.locator("#choose-today-issue").click();
        Locator search=page.locator("#today-existing-task-search");
        search.fill("CT-98");
        search.press("Enter");
        assertTrue(page.locator("[data-picked-label]").isDisabled());
        assertEquals(0,page.locator("[data-choice='similar']").count());
        assertTrue(planUpdates.isEmpty());
        search.fill("CT-980");search.press("Enter");
        assertEquals("CT-980 추가",page.locator("[data-picked-label]").textContent());
    }
    @Test void todayCanSearchLocalAndOtherAssigneesJiraIssuesInOnePicker() throws Exception {
        page.locator("#choose-today-issue").click();
        Locator search=page.getByRole(AriaRole.COMBOBOX,new Page.GetByRoleOptions().setName("할 일 또는 Jira 이슈 검색"));
        page.waitForResponse(r->r.url().contains("/api/jira/issue-search?q=CT-42"),()->search.fill("CT-42"));
        page.waitForCondition(()->!page.locator(".task-picker-empty").isVisible());
        assertEquals(1,page.locator("#today-existing-task-options [role=option]").filter(new Locator.FilterOptions().setHasText("CT-42")).count());
        search.press("Enter");
        page.locator("#existing-today-form [type=submit]").click();
        page.waitForCondition(()->!planUpdates.isEmpty());
        assertEquals("jira:CT-42",planUpdates.getLast().path("taskIds").get(0).asText());
        assertTrue(state.path("plan").findValuesAsText("id").contains("jira:CT-42"));
        assertEquals(0,updates.size());
        page.locator("#choose-today-issue").click();
        search.fill("다른 담당자");
        Locator remote=page.locator("#today-existing-task-options [role=option]").filter(new Locator.FilterOptions().setHasText("CT-99"));
        remote.waitFor();
        assertTrue(remote.innerText().contains("담당 다른 담당자"));
        assertEquals(0,page.locator("#today-jira-form").count());
        String screenshots=System.getProperty("work.ui.picker.screenshots","");
        if(!screenshots.isBlank()){Path dir=Files.createDirectories(Path.of(screenshots));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("today-issue-desktop.png")));}
        page.setViewportSize(390,844);
        assertTrue((Boolean)page.locator("#modal").evaluate("el=>el.scrollWidth<=el.clientWidth+1"));
        if(!screenshots.isBlank())page.screenshot(new Page.ScreenshotOptions().setPath(Path.of(screenshots).resolve("today-issue-mobile.png")));
        page.setViewportSize(1440,1000);
        search.fill("CT-98");
        assertEquals(0,remote.count());
        search.fill("CT-99");
        remote.click();
        page.locator("#existing-today-form [type=submit]").click();
        page.waitForCondition(()->updates.size()==1);
        assertEquals("CT-99",Json.text(updates.getFirst(),"jiraKey"));
        assertEquals("다른 담당자의 Jira 업무",Json.text(updates.getFirst(),"title"));
        assertTrue(updates.getFirst().path("today").asBoolean());
        assertFalse(updates.getFirst().has("assignee"));
        assertEquals(0,statusUpdates.size());
    }

    @Test void favoritesAndRecentIssuesAddToDraftWithoutAffectingTaskList() {
        state.set("recentWorklogIssues",Json.MAPPER.valueToTree(List.of(Json.obj("jiraKey","WOR-1431","title","실 주간 회의","lastDate","2026-11-05"))));
        page.reload();page.locator("[data-view='worklog']").click();
        page.locator("#favorite-issue-key").fill("WOR-1517");page.locator("#worklog-favorite-form [type='submit']").click();
        page.locator("[data-add-log-issue='WOR-1517']").waitFor();page.locator("[data-add-log-issue='WOR-1517']").click();page.locator(".log-duration").fill("2h");
        assertFalse((Boolean)page.locator(".recent-log-issues").evaluate("el=>el.open"));page.locator(".recent-log-issues>summary").click();page.locator("[data-add-log-issue='WOR-1431']").click();page.locator("[data-add-log-issue='WOR-1431']").click();
        assertEquals(2,page.locator(".log-key").count());assertEquals(2,state.path("tasks").size());
        page.locator("[data-log-favorite='WOR-1517']").click();page.waitForCondition(()->favoriteUpdates.size()==2);
        assertFalse(favoriteUpdates.get(1).path("favorite").asBoolean());assertEquals("2h",page.locator(".log-duration").first().inputValue());
    }
    @Test void syncedRegisteredTimeIsReadOnlyAndCombinedWithUnfinishedDraft() {
        state.set("registeredWorklogs",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","jiraKey","CT-1","title","개발","seconds",14400,"source","work-agent","confirmed",true),Json.obj("date","2026-11-06","jiraKey","WOR-1517","title","회의","seconds",14400,"source","jira","confirmed",true))));
        page.reload();page.locator("[data-view='worklog']").click();
        assertEquals(2,page.locator(".registered-log").count());assertEquals("8h",page.locator(".registered-heading>strong").textContent());
        page.locator("#add-worklog").click();page.locator(".log-key").fill("CT-2");page.locator(".log-duration").fill("1h");
        page.locator("#sync-worklogs").click();page.waitForCondition(()->worklogSyncCalls==1&&(Boolean)page.evaluate("!syncingWorklogs"));
        assertEquals("1h",page.locator(".log-duration").inputValue());assertEquals("9h",page.locator("#combined-worklog-total").textContent());assertTrue(page.locator(".worklog-combined").isVisible());
        assertEquals(0,page.locator(".registered-log input").count());
    }
    @Test void autoSyncRunsOnFirstOpenAndFailureKeepsDraftAndPreviousSnapshot() {
        state.set("sync",Json.MAPPER.createArrayNode());worklogSyncFails=true;
        page.reload();
        page.locator("[data-view='worklog']").click();page.waitForCondition(()->worklogSyncCalls==1&&(Boolean)page.evaluate("!syncingWorklogs"));
        page.locator("#add-worklog").click();page.locator(".log-key").fill("WOR-1517");page.locator(".log-duration").fill("3h");
        page.locator("#sync-worklogs").click();page.waitForCondition(()->worklogSyncCalls==2&&(Boolean)page.evaluate("!syncingWorklogs"));
        assertEquals("3h",page.locator(".log-duration").inputValue());assertEquals(2,worklogSyncCalls);
    }
    @Test void worklogWarningScreenshotAndResponsiveLayout() throws Exception {
        String output = System.getProperty("work.ui.worklog.screenshots", ""); if (output.isBlank()) return;
        Path directory = Path.of(output); Files.createDirectories(directory);
        state.set("registeredWorklogs",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","jiraKey","CT2612-40","title","요구사항 테스트 연결","seconds",14400,"source","work-agent","confirmed",true),Json.obj("date","2026-11-06","jiraKey","WOR-1517","title","플랫폼 주간 회의","seconds",14400,"source","jira","confirmed",true))));
        state.set("worklogFavorites",Json.MAPPER.valueToTree(List.of(Json.obj("jiraKey","WOR-1517","title","플랫폼 주간 회의"),Json.obj("jiraKey","WOR-1431","title","실 주간 회의"))));
        state.set("recentWorklogIssues",Json.MAPPER.valueToTree(List.of(Json.obj("jiraKey","CT2612-465","title","CI용 커맨드 구현","lastDate","2026-11-05"))));
        page.reload();
        page.locator("[data-view='worklog']").click(); page.locator("#add-worklog").click();
        page.locator(".log-key").fill("CT2612-486"); page.locator(".log-duration").fill("4");
        page.locator("#add-worklog").click(); page.locator(".log-key").nth(1).fill("WOR-1517"); page.locator(".log-duration").nth(1).fill("1h");
        page.locator("#add-worklog").click(); page.locator(".log-key").nth(2).fill("WOR-1431");
        page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("work-agent-worklog.png")).setFullPage(true).setAnimations(ScreenshotAnimations.DISABLED));
        page.setViewportSize(390, 844);
        assertTrue((Boolean) page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"));
        page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("work-agent-worklog-mobile.png")).setFullPage(true).setAnimations(ScreenshotAnimations.DISABLED));
    }
    @Test void reviewDraftsAreEditableEscapedAndSavedOnlyByExplicitButton() throws Exception {
        reviewJobs.add(Json.obj("id", "review", "kind", "review", "status", "ready", "title", "CI 실행 PR", "url", "https://bitbucket.org/team/repo/pull-requests/105", "sourceCommit", "abcdef123456", "summary", "검토 완료", "findings", List.of(Json.obj("id", "finding", "path", "file.go", "line", 12, "title", "실패 원인 누락", "comment", "<script>window.injected=true</script>", "evidence", List.of(Json.obj("path", "file.go", "line", 12, "side", "new", "quote", "return nil"))))));
        page.locator("[data-view='reviews']").click(); page.locator("[data-edit-review]").waitFor();
        assertNull(page.evaluate("window.injected")); assertEquals(0, pendingSaves);
        page.locator("[data-edit-review]").click(); page.locator("#review-text").fill("실패 원인이 표시되지 않습니다. 원인을 출력해 주세요.");
        page.locator("#review-edit [type='submit']").click(); page.waitForCondition(() -> !page.locator("#modal").isVisible() && page.locator(".review-comment").textContent().equals("실패 원인이 표시되지 않습니다. 원인을 출력해 주세요."));
        assertEquals("실패 원인이 표시되지 않습니다. 원인을 출력해 주세요.", page.locator(".review-comment").textContent());
        page.locator("[data-save-review]").click(); page.waitForCondition(() -> pendingSaves == 1 && page.locator(".review-card").textContent().contains("비공개 초안 저장됨"));
        assertTrue(page.locator(".review-card").textContent().contains("비공개 초안 저장됨"));
        page.locator("#refresh-reviews").click(); page.waitForCondition(() -> reviewRefreshes == 1 && !page.locator("#refresh-reviews").isDisabled());
        page.locator("#pr-url").fill("https://bitbucket.org/another/project/pull-requests/21"); page.locator("#review-request [type='submit']").click();
        page.waitForCondition(() -> reviewRequests.size() == 1); assertTrue(Json.text(reviewRequests.getFirst(), "url").contains("another/project"));
        String output = System.getProperty("work.ui.review.screenshots", "");
        if (!output.isBlank()) { Path directory = Path.of(output); Files.createDirectories(directory); page.screenshot(new Page.ScreenshotOptions().setPath(directory.resolve("work-agent-pr-reviews.png")).setFullPage(true)); }
        page.setViewportSize(390, 844); assertTrue((Boolean) page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"));
    }
    @Test void selectedTasksCanBeAddedToTodayInOneRequest() {
        page.locator("[data-view='plan']").click();
        page.locator("#select-all-tasks").check();
        assertFalse(page.locator("#bulk-today").isDisabled());
        page.locator("#bulk-today").click();
        page.waitForCondition(()->planUpdates.size()==1 && state.path("plan").size()==2);
        assertEquals(1,planUpdates.getFirst().path("taskIds").size());
        assertEquals("jira:CT-42",planUpdates.getFirst().path("taskIds").get(0).asText());
        assertEquals("local",state.path("plan").get(0).path("id").asText());
    }
    @Test void reviewContentIsStructuredReadableAndSafeAcrossPolling() throws Exception {
        ObjectNode finding=Json.obj("id","readable-finding","title","재요청 때 저장이 중복됩니다","path","src/service.java","line",42,"severity","medium","comment","첫 요청이 끝나기 전에 다시 누르면 같은 항목이 저장됩니다.\n\n등록 중 버튼을 비활성화해 주세요.","trigger","저장 요청 중 다시 클릭","expected","한 번만 저장","actual","두 번 저장","reasoning","호출부에 중복 방지가 없습니다.","impact","워크로그 시간이 중복 집계됩니다.","fix","중복 저장을 막습니다.","evidence",List.of(Json.obj("path","src/service.java","line",42,"side","new","quote","if (count < 2) { save(); }"),Json.obj("path","spec.md","line",3,"side","old","quote","요청당 한 번만 저장합니다.")));
        ObjectNode job=Json.obj("id","readable-review","kind","review","status","ready","title","CT-42 저장 개선","url","https://bitbucket.org/team/repo/pull-requests/105","sourceCommit","abcdef123456","readingGuide","목적: `save()`의 중복 호출을 막습니다. 주요 흐름: 저장 중 상태를 확인합니다. 먼저 읽을 파일: 1) `src/service.java` 2) `spec.md` 확인한 것: 코드를 읽었습니다. 확인하지 못한 것: 테스트는 실행하지 않았습니다.","summary","변경 파일 2개, 지적 1개입니다.","findings",List.of(finding),"limitations",List.of("외부 서버는 확인하지 못했습니다."));
        reviewJobs.add(job);page.locator("[data-view='reviews']").click();page.locator(".review-card").waitFor();
        assertTrue(page.locator(".review-prose h4").count()>=4);assertEquals(2,page.locator(".review-prose ol li").count());
        assertTrue(page.locator(".review-prose code").first().textContent().contains("save()"));
        assertEquals("none",page.locator(".review-assessment").evaluate("el=>getComputedStyle(el,'::before').content"));
        Locator guide=page.locator(".pr-review-guide");assertFalse((Boolean)guide.evaluate("el=>el.open"));
        guide.locator(":scope > summary").click();job.put("summary","갱신된 검토 결과");page.evaluate("updateReviews()");assertTrue((Boolean)guide.evaluate("el=>el.open"));
        guide.locator(":scope > summary").click();job.put("summary","닫은 상태도 유지");page.evaluate("updateReviews()");assertFalse((Boolean)guide.evaluate("el=>el.open"));guide.locator(":scope > summary").click();
        page.locator(".review-finding details").first().locator(":scope > summary").click();
        assertTrue(page.locator(".review-rationale").innerText().contains("워크로그 시간이 중복 집계됩니다."));
        page.locator(".review-finding details").last().locator(":scope > summary").click();
        assertEquals(2,page.locator(".review-evidence").count());assertTrue(page.locator(".review-evidence").first().innerText().contains("검토 커밋"));
        assertEquals("if (count < 2) { save(); }",page.locator(".review-evidence pre code").first().textContent());
        String screenshots=System.getProperty("work.ui.readability.screenshots","");
        for(int width:List.of(1440,760,390)) {page.setViewportSize(width,1000);assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));if(!screenshots.isBlank()){Path dir=Files.createDirectories(Path.of(screenshots));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("review-"+width+".png")).setFullPage(true));}}
        job.put("readingGuide","## 목적\n`<img src=x onerror=alert(1)>`\n\n<script>alert(1)</script>\n\n```java\nif (x < 2) save();\n``` ");page.evaluate("updateReviews()");
        assertEquals(0,page.locator(".review-prose img,.review-prose script").count());assertTrue(page.locator(".pr-review-guide .review-prose").textContent().contains("<script>"));
        assertEquals(1,page.locator(".review-prose pre code").count());
    }
    @Test void existingStoredReviewUsesSectionsWithoutRunningAnotherReview() throws Exception {
        String fixture=System.getProperty("work.ui.readability.fixture","");Assumptions.assumeTrue(!fixture.isBlank());
        reviewJobs.add((ObjectNode)Json.read(Files.readString(Path.of(fixture),StandardCharsets.UTF_8)));
        page.locator("[data-view='reviews']").click();page.locator(".pr-review-guide").waitFor();
        assertFalse((Boolean)page.locator(".pr-review-guide").evaluate("el=>el.open"));page.locator(".pr-review-guide>summary").click();
        assertTrue(page.locator(".pr-review-guide h4").count()>=5);assertTrue(page.locator(".pr-review-guide code").count()>0);
        String output=System.getProperty("work.ui.readability.screenshots","");
        if(!output.isBlank()){Path dir=Files.createDirectories(Path.of(output));for(int width:List.of(1440,390)){page.setViewportSize(width,1000);assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("existing-review-"+width+".png")).setFullPage(true));}}
        assertTrue(reviewRequests.isEmpty());assertEquals(0,pendingSaves);
    }
    @Test void replyCommentAndItsEvidenceRemainSeparate() {
        reviewJobs.add(Json.obj("id","design-reply","kind","reply","replyKind","design","status","ready","title","CT-42 설계 검토","url","https://bitbucket.org/team/repo/pull-requests/105","sourceCommit","head","reply","제안의 조건을 확인했습니다.","replyEvidence",List.of(Json.obj("path","spec.md","line",12,"side","new","quote","조건이 일치할 때만 실행합니다."))));
        page.locator("[data-view='reviews']").click();page.locator(".review-finding").waitFor();
        assertTrue(page.locator(".review-finding h3").textContent().contains("설계 제안 검토"));
        assertEquals("제안의 조건을 확인했습니다.",page.locator(".review-comment").textContent());
        page.locator(".review-finding details summary").click();assertEquals("spec.md:12",page.locator(".review-evidence figcaption code").textContent());
        assertFalse(page.locator(".review-comment").textContent().contains("조건이 일치"));assertEquals(0,pendingSaves);
    }
    @Test void reviewDetailsStayOpenAcrossUnchangedAndChangedPollingResponses() {
        ObjectNode job=Json.obj("id","stable-review","kind","review","status","running","title","CI PR","url","https://bitbucket.org/team/repo/pull-requests/105","sourceCommit","head","findings",List.of(),"limitations",List.of("외부 실행은 하지 않았습니다."));
        reviewJobs.add(job);
        page.locator("[data-view='reviews']").click();
        Locator detail=page.locator(".review-card details").last();
        detail.locator("summary").click();detail.evaluate("el=>el.dataset.marker='kept'");
        page.evaluate("updateReviews()");
        assertEquals("kept",detail.getAttribute("data-marker"));
        assertTrue((Boolean)detail.evaluate("el=>el.open"));
        job.put("status","ready");page.evaluate("updateReviews()");
        assertTrue((Boolean)detail.evaluate("el=>el.open"));
        detail.locator("summary").click();job.put("summary","갱신 완료");page.evaluate("updateReviews()");
        assertFalse((Boolean)detail.evaluate("el=>el.open"));
    }
    @Test void reviewListSupportsHumanCompletionRestoreClosedHistoryAndHeadChanges() throws Exception {
        ObjectNode active=Json.obj("id","active","kind","review","status","ready","title","CT-42 현재 검토","url","https://bitbucket.org/team/repo/pull-requests/105","sourceCommit","head","prState","OPEN","listGroup","active","readingGuide","목적: 검토할 변경입니다.");
        reviewJobs.add(active);
        for(String status:List.of("MERGED","DECLINED"))reviewJobs.add(Json.obj("id",status,"title",status+" 종료된 PR","sourceCommit","head","status","ready","prState",status,"listGroup","closed"));
        reviewJobs.add(Json.obj("id","history","title","이전 실행","sourceCommit","old","status","ready","listGroup","history"));
        page.locator("[data-view='reviews']").click();page.locator("[data-review-id='active']").waitFor();
        assertEquals(1,page.locator(".review-card").count());
        page.locator("[data-review-decision='active']").click();
        page.waitForCondition(()->page.locator(".review-card").count()==0);
        assertEquals(1,reviewDecisions.size());assertEquals("ready",Json.text(active,"status"));
        page.locator("[data-review-filter='completed']").click();page.locator("[data-review-id='active']").waitFor();
        assertEquals("복원",page.locator("[data-review-decision='active']").textContent());
        page.locator("[data-review-decision='active']").click();page.waitForCondition(()->page.locator(".review-card").count()==0);
        page.locator("[data-review-filter='active']").click();page.locator("[data-review-id='active']").waitFor();
        page.locator("[data-review-decision='active']").click();page.waitForCondition(()->page.locator(".review-card").count()==0);
        active.put("headChanged",true).put("listGroup","active");page.evaluate("updateReviews()");
        assertTrue(page.locator("[data-review-id='active']").textContent().contains("새 커밋 있음"));
        assertEquals("복원",page.locator("[data-review-decision='active']").textContent());
        page.locator("[data-review-filter='closed']").click();page.waitForCondition(()->page.locator(".review-card").count()==2);
        page.locator("[data-review-filter='all']").click();page.waitForCondition(()->page.locator(".review-card").count()==4);
        page.locator("#refresh-review-states").click();page.waitForCondition(()->reviewStateReads==1&&!page.locator("#refresh-review-states").isDisabled());
        assertEquals(0,reviewRefreshes);assertEquals(0,pendingSaves);assertTrue(reviewRequests.isEmpty());
        String output=System.getProperty("work.ui.management.screenshots","");
        for(int width:List.of(1440,760,390)){
            page.setViewportSize(width,1000);assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));
            if(!output.isBlank()){Path dir=Files.createDirectories(Path.of(output));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("review-management-"+width+".png")).setFullPage(true));}
        }
    }
    @Test void reviewCompletionIsDisabledDuringWorkAndOnOldUnreviewedHead() {
        reviewJobs.add(Json.obj("id","running","title","검토 중","status","running","sourceCommit","head"));
        reviewJobs.add(Json.obj("id","old","title","이전 head","status","ready","sourceCommit","old","headChanged",true));
        reviewJobs.add(Json.obj("id","no-findings","title","지적 없음","status","ready","automatic",true,"sourceCommit","head","findings",List.of()));
        page.locator("[data-view='reviews']").click();page.locator("[data-review-id='old']").waitFor();
        assertTrue(page.locator("[data-review-decision='running']").isDisabled());
        assertTrue(page.locator("[data-review-decision='old']").isDisabled());
        assertFalse(page.locator("[data-review-decision='no-findings']").isDisabled());
    }
    @Test void followupButtonsHaveSpaceAndCalendarDeleteStaysBesideEachEvent() throws Exception {
        state.set("draftDigest",Json.obj("prs",List.of(Json.obj("id","draft-layout","number",105,"title","CT-42 변경 결과","url","https://bitbucket.org/team/repo/pull-requests/105","reviewed",false,"suggestions",List.of(Json.obj("id","layout-followup","kind","followup","title","내보내기 목록 생성과 가져오기 복원 호출 단위 테스트 추가","reason","PR 설명에 남아 있는 후속 작업입니다."))))));
        state.set("meetings",Json.MAPPER.valueToTree(List.of(
            Json.obj("id","calendar:leave","googleEventId","leave","title","강규환 휴가","allDay",true,"date","2026-11-06","endDate","2026-11-08","calendarUrl","https://calendar.google.com/calendar/event?eid=leave"),
            Json.obj("id","calendar:meeting","googleEventId","meeting","title","배포 검증 결과와 후속 작업을 함께 확인하는 데일리 미팅","start","2026-11-06T09:00:00+09:00","end","2026-11-06T10:00:00+09:00","calendarUrl","https://calendar.google.com/calendar/event?eid=meeting"))));
        page.reload();page.locator(".draft-followups>summary").click();page.locator("[data-dismiss-followup='layout-followup']").waitFor();
        String screenshots=System.getProperty("work.ui.actions.screenshots","");
        for(int width:List.of(1440,1000,760,390)) {
            page.setViewportSize(width,1000);
            BoundingBox add=page.locator("[data-accept-followup='layout-followup']").boundingBox(),dismiss=page.locator("[data-dismiss-followup='layout-followup']").boundingBox();
            boolean sameLine=dismiss.y<add.y+add.height&&add.y<dismiss.y+dismiss.height;
            assertTrue(sameLine?dismiss.x-add.x-add.width>=11:dismiss.y-add.y-add.height>=11,"Followup action gap at "+width);
            for(String id:List.of("calendar:leave","calendar:meeting")) {
                Locator row=page.locator(".schedule-row").filter(new Locator.FilterOptions().setHas(page.locator("[data-delete-meeting='"+id+"']")));
                BoundingBox body=row.locator("div").boundingBox(),remove=row.locator("[data-delete-meeting]").boundingBox();
                assertTrue(remove.x>=body.x+body.width+8,"Delete must stay to the right at "+width);
                assertTrue(remove.y<=body.y+8,"Delete must stay on the event row at "+width);
            }
            assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));
            if(!screenshots.isBlank()){Path dir=Files.createDirectories(Path.of(screenshots));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("actions-"+width+".png")).setFullPage(true));}
        }
        page.locator("[data-dismiss-followup='layout-followup']").click();page.waitForCondition(()->page.locator("[data-dismiss-followup='layout-followup']").count()==0);
    }
    @Test void draftResultsAndProposalsShareOneSectionAndRequireExplicitSelection() {
        state.set("draftDigest",Json.obj("generatedAt","2026-11-05T22:30:00Z","from","2026-11-04T15:00:00Z","until","2026-11-05T22:30:00Z","errors",List.of(),"prs",List.of(Json.obj("id","draft","number",105,"title","CT-42 CI 구현","url","https://bitbucket.org/team/repo/pull-requests/105","summary","PR 설명 요약","reviewed",false,"reviewSuggestion",Json.obj("id","review-draft"),"suggestions",List.of(Json.obj("id","followup-draft","title","배포 문서 작성","reason","PR에 남은 작업으로 기록돼 있습니다."))))));
        page.reload();page.getByRole(AriaRole.HEADING,new Page.GetByRoleOptions().setName("작업 결과와 다음 할 일").setExact(true)).waitFor();
        Locator proposals=page.locator(".draft-followups>summary");
        assertEquals("후속 작업 제안 1건",proposals.innerText());
        assertFalse(page.locator("[data-accept-followup='followup-draft']").isVisible());
        assertEquals("PR 검토를 오늘 할 일에 추가",page.locator("[data-accept-followup='review-draft']").innerText());
        proposals.click();
        assertFalse(page.locator(".proposal-evidence p").isVisible());
        assertTrue(page.locator("[data-accept-followup='followup-draft']").isVisible());
        page.locator(".proposal-evidence>summary").click();assertTrue(page.locator(".proposal-evidence p").isVisible());
        page.locator("[data-today-status='all']").click();assertTrue(page.locator(".proposal-evidence p").isVisible());
        assertTrue(acceptedFollowups.isEmpty());
        page.locator("[data-accept-followup='review-draft']").click();
        page.waitForCondition(()->acceptedFollowups.size()==1&&page.locator("[data-accept-followup='review-draft']").isDisabled());
        assertEquals(List.of("review-draft"),acceptedFollowups);
        page.locator("[data-draft-reviewed='draft']").click();
        page.waitForCondition(()->page.locator("[data-draft-reviewed='draft']").textContent().equals("다시 검토 대기로"));
    }
    @Test void emptyRecommendationsStayCompactAndManualDisclosureChoicesSurviveRenders() {
        state.set("todayGroups",Json.MAPPER.valueToTree(List.of(
                Json.obj("id","recent","title","최근 진행 작업","description","최근 작업한 업무입니다","tasks",List.of(state.path("tasks").get(1))),
                Json.obj("id","due","title","마감이 다가오는 일","description","일주일 안에 마감되는 업무입니다","tasks",List.of()))));
        page.reload();
        Locator recent=page.locator("[data-board-group='recent']"),empty=page.locator("[data-board-group='due']");
        assertEquals("true",recent.getAttribute("aria-pressed"));assertEquals("false",empty.getAttribute("aria-pressed"));
        empty.click();
        page.locator("[data-today-status='all']").click();
        assertEquals("false",recent.getAttribute("aria-pressed"));assertEquals("true",empty.getAttribute("aria-pressed"));
        assertTrue(page.locator(".candidate-empty").isVisible());
        page.locator("[data-view='worklog']").click();
        assertFalse(page.locator(".worklog-combined").isVisible());
        assertTrue(page.locator("#duration-total").isVisible());assertEquals("0h",page.locator("#duration-total").textContent());
    }
    List<JsonNode> fixtureWorkDay(String date) {
        if(date.equals(Json.text(state,"date"))){List<JsonNode> rows=new ArrayList<>();state.path("todayWork").forEach(rows::add);return rows;}
        if(date.equals(Json.text(state,"previousWorkDate"))){List<JsonNode> rows=new ArrayList<>();state.path("previousWork").forEach(rows::add);return rows;}
        return new ArrayList<>(otherWorkDays.getOrDefault(date,List.of()));
    }
    void openPreviousReview() {
        page.locator(".work-reconciliation>.review-summary").click();
        page.locator("[data-review-day='"+Json.text(state,"previousWorkDate")+"']").click();
    }
    @Test void completedJiraIssueOutsideTheTaskListCanBeSelectedInPreviousWork() {
        state.put("previousWorkDate","2026-11-05");
        page.reload();openPreviousReview();
        page.locator("#add-previous-work").click();
        page.locator("#past-work-task-search").fill("CT2612-427");
        page.getByRole(AriaRole.OPTION,new Page.GetByRoleOptions().setName("CT2612-427 완료된 패키지 테스트")).click();
        assertEquals("done",page.locator("#past-work-outcome").inputValue());
        page.locator("#past-work-form [type='submit']").click();
        page.locator("[data-work-outcome='jira:CT2612-427']").waitFor();
        assertEquals("CT2612-427",Json.text(addedPastWork.getFirst(),"jiraKey"));
        assertEquals("2026-11-05",Json.text(addedPastWork.getFirst(),"date"));
        assertTrue(updates.isEmpty());
        assertTrue(statusUpdates.isEmpty());
        assertTrue(planUpdates.isEmpty());
    }
    @Test void previousWorkSharingNoteSavesOnTheSelectedDayWithoutChangingOutcome() {
        state.put("previousWorkDate","2026-11-05");
        state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","local","taskId","local","title","검토할 업무","planned",true,"outcome","unconfirmed"))));
        page.reload();openPreviousReview();
        Locator action=page.locator("[data-work-note='local']");
        action.click();
        Locator note=page.locator("#work-note-text");
        note.fill("검토 중\n테스트 결과 공유");
        page.locator("#work-note-form [type='submit']").click();
        Locator preview=page.locator(".work-day-row .today-sharing p");
        preview.waitFor();
        assertEquals("검토 중\n테스트 결과 공유",preview.textContent());
        assertEquals("2026-11-05",Json.text(workDayUpdates.getFirst(),"date"));
        assertFalse(workDayUpdates.getFirst().has("outcome"));
        assertEquals("unconfirmed",page.locator("[data-work-outcome='local']").inputValue());
        action.click();
        assertEquals("검토 중\n테스트 결과 공유",note.inputValue());
    }
    @Test void yesterdayStartsWithPlannedWorkAndAddsSelectedCompletedWorkWithoutChangingJira() throws Exception {
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","local","taskId","local","title","계획만 한 업무","planned",true,"inInitialPlan",true,"inFinalPlan",true,"observed",false,"outcome","unconfirmed"),Json.obj("workId","jira:CT-42","taskId","jira:CT-42","title","두번째 계획","planned",true,"inInitialPlan",true,"inFinalPlan",true,"observed",false,"outcome","unconfirmed"))));
        pastWorkCandidates.add(Json.obj("workId","jira:CT2612-518","taskId","jira:CT2612-518","title","LCOV 옵션 추가","jiraKey","CT2612-518","issueUrl","https://example.atlassian.net/browse/CT2612-518","evidence",Json.obj("messageCount",42)));
        ((ArrayNode)state.path("tasks")).add(task("jira:CT2612-518","CT2612-518","LCOV 옵션 추가"));
        page.reload();openPreviousReview();
        assertEquals(2,page.locator(".work-day-row").count());assertFalse(page.locator(".work-reconciliation").textContent().contains("LCOV 옵션 추가"));
        page.locator("[data-work-outcome='local']").selectOption("not-started");page.waitForCondition(()->workDayUpdates.size()==1);
        page.locator("#add-previous-work").click();page.locator("[data-choose-past-work='jira:CT2612-518']").waitFor();
        assertEquals("https://example.atlassian.net/browse/CT2612-518",page.locator(".past-work-candidate a").getAttribute("href"));
        page.locator("[data-choose-past-work='jira:CT2612-518']").click();page.locator("#past-work-outcome").selectOption("done");page.locator("#past-work-form [type='submit']").click();
        page.waitForCondition(()->addedPastWork.size()==1&&page.locator(".work-day-row").count()==3);
        assertEquals("2026-11-05",Json.text(addedPastWork.getFirst(),"date"));assertEquals("done",page.locator("[data-work-outcome='jira:CT2612-518']").inputValue());assertTrue(statusUpdates.isEmpty());
        assertFalse(page.locator(".work-reconciliation").textContent().contains("오늘 분량 완료"));
        assertEquals("https://example.atlassian.net/browse/CT2612-518",page.locator(".work-reconciliation a").getAttribute("href"));
        String screenshots=System.getProperty("work.ui.workflow.screenshots","");if(!screenshots.isBlank()){Path output=Files.createDirectories(Path.of(screenshots));page.screenshot(new Page.ScreenshotOptions().setPath(output.resolve("workflow-desktop.png")).setFullPage(true));page.setViewportSize(390,844);assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth <= innerWidth"));page.screenshot(new Page.ScreenshotOptions().setPath(output.resolve("workflow-mobile.png")).setFullPage(true));}
    }
    @Test void handwrittenPastWorkAndExistingTasksCanBeAddedWithoutCreatingATodayTask() {
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.createArrayNode());page.reload();openPreviousReview();
        page.locator("#add-previous-work").click();page.locator("#past-work-task-search").fill("CT-42");page.getByRole(AriaRole.OPTION,new Page.GetByRoleOptions().setName("CT-42 CI 보고서 검토").setExact(true)).click();page.locator("#past-work-outcome").selectOption("done");page.locator("#past-work-form [type='submit']").click();page.waitForCondition(()->addedPastWork.size()==1);
        assertEquals("jira:CT-42",Json.text(addedPastWork.getFirst(),"taskId"));
        page.locator("#add-previous-work").click();page.locator("#past-work-title").fill("기록이 없는 고객 미팅");page.locator("#past-work-outcome").selectOption("done");page.locator("#past-work-form [type='submit']").click();page.waitForCondition(()->addedPastWork.size()==2);
        assertEquals("기록이 없는 고객 미팅",Json.text(addedPastWork.get(1),"title"));assertEquals("",Json.text(addedPastWork.get(1),"taskId"));assertTrue(updates.isEmpty());assertTrue(planUpdates.isEmpty());
    }
    @Test void carryoverIncludesJiraLinksAndRecentWorkDate() {
        state.set("carryover",Json.MAPPER.valueToTree(List.of(Json.obj("taskId","jira:CT-42","title","다시 볼 업무","jiraKey","CT-42","issueUrl","https://example.atlassian.net/browse/CT-42","date","2026-11-05","reason","진행한 업무입니다."))));
        page.reload();page.locator(".board-candidate a").waitFor();assertEquals("https://example.atlassian.net/browse/CT-42",page.locator(".board-candidate a").getAttribute("href"));assertTrue(page.locator(".board-candidate").textContent().contains("2026-11-05"));
    }
    @Test void aPreviouslyCheckedSessionPrefillsTheSuggestedExistingTaskWhenLinking() {
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","session:claude:legacy","title","CT-42 이전 작업명","jiraKey","CT-42","suggestedTaskId","jira:CT-42","outcome","progress","confirmed",true))));
        page.reload();openPreviousReview();page.locator("[data-link-work='session:claude:legacy']").click();assertEquals("jira:CT-42",page.locator("#link-task").inputValue());
    }
    @Test void unlinkedActualWorkCanBeSavedAndNewActivityCanBeAddedWithoutLosingEnteredTime() {
        state.set("worklogCandidates",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","workId","activity:first","title","Jira 발급 전 설계 논의","jiraKey",""))));
        page.reload();page.locator("[data-view='worklog']").click();assertEquals("",page.locator(".log-key").inputValue());
        assertTrue(page.locator(".worklog-task-title").textContent().contains("설계 논의"));page.locator(".log-duration").fill("2h");
        page.locator("#worklog-form [type='submit']").click();page.waitForCondition(()->!savedWorklogs.isEmpty());
        assertEquals("activity:first",Json.text(savedWorklogs.getFirst().path("items").get(0),"workId"));
        ((ArrayNode)state.path("worklogCandidates")).add(Json.obj("date","2026-11-06","workId","activity:second","title","추가 고객 지원","jiraKey",""));
        page.reload();page.locator("[data-view='worklog']").click();page.locator("[data-add-worklog-work='activity:second']").click();
        assertEquals(2,page.locator("#worklog-rows .worklog-input-row").count());assertEquals("2h",page.locator(".log-duration").first().inputValue());
        assertTrue(page.locator("#post-worklog").isDisabled());
    }
    @Test void followupsRemainAfterPrReviewAndCanBeExcludedFromTheCombinedSection() {
        var proposals=List.of(Json.obj("id","remaining","kind","followup","sourceDraftResultId","reviewed-pr","sourcePrUrl","https://bitbucket.org/team/repo/pull-requests/1","title","검토 뒤 남은 배포 문서","reason","PR에서 다음 작업으로 확인했습니다."));
        state.set("boardProposals",Json.MAPPER.valueToTree(proposals));state.set("boardFollowups",Json.MAPPER.valueToTree(proposals));
        page.reload();page.locator("[data-board-group='followup']").click();
        Locator card=page.locator("article[data-board-candidate='remaining']");
        assertFalse(card.locator(".proposal-evidence p").isVisible());
        card.locator(".proposal-evidence summary").click();assertTrue(card.locator(".proposal-evidence p").isVisible());
        card.locator(".task-menu summary").click();
        page.locator("[data-dismiss-followup='remaining']").click();page.waitForCondition(()->card.count()==0);
        page.locator("[data-restore-followup='remaining']").click();card.waitFor();
    }
    @Test void longTaskOptionsCannotOverflowTheLinkingDialogAndSearchUsesFullWidthControls() throws Exception {
        ((ArrayNode)state.path("tasks")).add(task("long","CT-99","긴 업무 제목 "+"VeryLongUnbrokenIssueTitle".repeat(25)));
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","session:claude:overflow","title","기존 업무 연결","outcome","progress"))));
        page.reload();openPreviousReview();page.locator("[data-link-work='session:claude:overflow']").click();page.locator("#link-task-search").fill("CT-99");
        assertTrue((Boolean)page.locator("#modal").evaluate("el=>el.scrollWidth<=el.clientWidth+1"));
        for(int width:List.of(390,660)){page.setViewportSize(width,844);assertTrue((Boolean)page.locator("#modal").evaluate("el=>el.scrollWidth<=el.clientWidth+1"));}
        String screenshots=System.getProperty("work.ui.fixes.screenshots","");if(!screenshots.isBlank()){Path output=Files.createDirectories(Path.of(screenshots));page.screenshot(new Page.ScreenshotOptions().setPath(output.resolve("link-dialog.png")));}
        page.locator("#close-modal").click();page.locator("#add-previous-work").click();
        assertTrue(page.locator("#past-work-search").boundingBox().height>=38);
        assertTrue((Boolean)page.locator("#past-work-search").evaluate("el=>el.getBoundingClientRect().width>=el.parentElement.clientWidth*0.9"));
        if(!screenshots.isBlank())page.screenshot(new Page.ScreenshotOptions().setPath(Path.of(screenshots).resolve("past-work-dialog.png")));
    }
    @Test void repositoryConnectionIsPrimaryAndExternalSpecsRemainOptional() {
        page.locator("[data-view='reviews']").click();
        page.locator("#review-repository").locator("..").locator("summary").first().click();
        assertTrue(page.locator("#review-local-path").isVisible());assertFalse(page.locator("#review-repository-sources").isVisible());
    }
    @Test void bulkTypeChangePreservesDifferentGroupsAndExplicitGroupRemovalPreservesTypes() {
        ((ObjectNode)state.path("tasks").get(0)).put("workGroup","첫 묶음");((ObjectNode)state.path("tasks").get(1)).put("workGroup","둘째 묶음");
        page.reload();page.locator("[data-view='plan']").click();page.locator("#select-all-tasks").check();page.locator("#bulk-group").click();
        page.locator("#bulk-work-type").selectOption("품질·성능");page.locator("#group-form [type='submit']").click();page.waitForCondition(()->groupUpdates.size()==1);
        assertEquals("품질·성능",Json.text(groupUpdates.getFirst(),"workType"));assertFalse(groupUpdates.getFirst().has("workGroup"));
        assertEquals("첫 묶음",Json.text(state.path("tasks").get(0),"workGroup"));
        page.locator("#bulk-group").click();page.locator("#clear-bulk-group").click();page.locator("#group-form [type='submit']").click();page.waitForCondition(()->groupUpdates.size()==2);
        assertEquals("",Json.text(groupUpdates.get(1),"workGroup"));assertFalse(groupUpdates.get(1).has("workType"));
    }
    @Test void savingALocalRepositoryDoesNotEraseUntouchedExternalReferences() {
        page.locator("[data-view='reviews']").click();page.locator("#review-repository").locator("..").locator("summary").first().click();
        page.locator("#review-repository-name").fill("team/repo");page.locator("#review-local-path").fill("D:/Git/repo");page.locator("#review-repository [type='submit']").click();
        page.waitForCondition(()->workspaceUpdates.size()==1);assertTrue(referenceUpdates.isEmpty());
        page.locator(".external-review-sources>summary").click();page.locator("#review-repository-sources").fill("https://bitbucket.org/team/specs/src/main/contract.md");page.locator("#review-repository [type='submit']").click();page.waitForCondition(()->referenceUpdates.size()==1);
        assertEquals(1,workspaceUpdates.size());
    }
    @Test void oldUnreviewedEmptySuggestionsAreRemovedWhileTypedTimeManualIssuesAndSavedDraftsSurvive() {
        ObjectNode saved=Json.obj("workId","session:saved","title","저장한 시간 미정 업무","jiraKey","CT-9","seconds",0,"marker","saved-marker","state","draft");
        state.set("worklogs",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","items",List.of(saved)))));
        page.evaluate("value=>localStorage.setItem('work-agent.worklog-editor:2026-11-06',JSON.stringify(value))",List.of(
                Map.of("workId","session:old-auto","title","하네스 자동 실행","jiraKey","","duration","","marker","auto"),
                Map.of("workId","session:typed","title","시간을 입력한 업무","jiraKey","","duration","2h","marker","typed"),
                Map.of("jiraKey","WOR-1517","duration","","marker","manual"),
                Map.of("workId","session:saved","title","저장한 시간 미정 업무","jiraKey","CT-9","duration","","marker","saved-marker")));
        page.reload();page.locator("[data-view='worklog']").click();
        assertEquals(3,page.locator("#worklog-rows .worklog-input-row").count());assertEquals("2h",page.locator(".log-duration").first().inputValue());assertFalse(page.locator("#worklog-rows").textContent().contains("하네스 자동 실행"));
        assertEquals("WOR-1517",page.locator(".log-key").nth(1).inputValue());assertEquals("CT-9",page.locator(".log-key").nth(2).inputValue());
    }
    @Test void todayIsVisibleFirstAndActualWorkCanBeEditedForTodayPreviousAndAnyDate() throws Exception {
        state.put("previousWorkDate","2026-11-05");
        state.set("todayWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","local","taskId","local","title","오늘 수행","planned",true,"outcome","unconfirmed"))));
        state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","local","taskId","local","title","어제 수행","planned",true,"outcome","progress"))));
        otherWorkDays.put("2026-11-04",List.of(Json.obj("workId","older","title","날짜 지정 업무","outcome","progress")));
        ObjectNode card=task("local","","오늘 수행").put("planned",true).put("canCopy",true).put("workId","local").put("outcome","unconfirmed");
        state.set("board",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","editable",true,"canRecord",true,"cards",List.of(card)))));
        page.reload();assertFalse((Boolean)page.locator(".work-reconciliation").evaluate("el=>el.open"));
        assertEquals("수행 기록",page.locator(".work-reconciliation>summary strong").innerText());
        assertTrue(page.locator(".plan-board").boundingBox().y<page.locator(".work-reconciliation").boundingBox().y);
        assertTrue(page.locator(".plan-board-card").boundingBox().y<700);
        page.setViewportSize(390,844);assertTrue(page.locator(".plan-board-card").boundingBox().y<844);assertTrue((Boolean)page.evaluate("document.documentElement.scrollWidth<=innerWidth"));
        page.setViewportSize(1440,1000);page.locator(".review-summary").click();
        assertEquals("계획에 없던 일 기록",page.locator("#add-previous-work").innerText());
        page.locator("[data-work-outcome='local']").selectOption("done");page.waitForCondition(()->workDayUpdates.size()==1);
        assertEquals("2026-11-06",Json.text(workDayUpdates.getFirst(),"date"));
        assertTrue((Boolean)page.locator(".work-reconciliation").evaluate("el=>el.open"));
        page.locator("[data-review-day='2026-11-05']").click();assertEquals("progress",page.locator("[data-work-outcome='local']").inputValue());
        page.locator("#work-review-date").fill("2026-11-04");page.locator("[data-work-outcome='older']").selectOption("done");page.waitForCondition(()->workDayUpdates.size()==2);
        assertEquals("2026-11-04",Json.text(workDayUpdates.get(1),"date"));assertEquals("done",page.locator("[data-work-outcome='older']").inputValue());assertTrue(statusUpdates.isEmpty());
        String output=System.getProperty("work.ui.layout.screenshots","");if(!output.isBlank()){Path dir=Files.createDirectories(Path.of(output));page.locator("[data-review-day='2026-11-06']").click();page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("today-desktop.png")).setFullPage(true));page.setViewportSize(390,844);page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("today-mobile.png")).setFullPage(true));}
    }
    @Test void recentIssuesStartCollapsedAndWorklogDayReviewKeepsTypedHours() {
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","jira:CT-42","taskId","jira:CT-42","title","어제 업무","outcome","progress"))));
        state.set("recentWorklogIssues",Json.MAPPER.valueToTree(List.of(Json.obj("jiraKey","WOR-1517","title","정기 회의"))));
        page.reload();page.locator("[data-view='worklog']").click();assertFalse((Boolean)page.locator(".recent-log-issues").evaluate("el=>el.open"));
        page.locator("[data-log-day='2026-11-05']").click();page.locator("#add-worklog").click();page.locator(".log-key").fill("WOR-1517");page.locator(".log-duration").fill("2h");
        page.locator(".work-reconciliation>.review-summary").click();page.locator("[data-work-outcome='jira:CT-42']").selectOption("done");page.waitForCondition(()->workDayUpdates.size()==1);
        assertEquals("2026-11-05",Json.text(workDayUpdates.getFirst(),"date"));assertEquals("2h",page.locator(".log-duration").inputValue());assertEquals("WOR-1517",page.locator(".log-key").inputValue());
    }
    @Test void configuredTypesAreSharedByEditingBulkChangesAndFiltersAndLegacyValuesSurvive() {
        configuredWorkTypes=List.of("회의","버그 수정","사용자 분류");((ObjectNode)state.path("tasks").get(0)).put("workType","이전 분류");page.reload();
        page.locator("#today-list [data-edit-task='local']").click();assertEquals("이전 분류",page.locator("#field-workType").inputValue());
        assertEquals(1,page.locator("#field-workType option[value='']").count());assertTrue(page.locator("#field-workType").textContent().contains("사용자 분류"));page.locator("#close-modal").click();
        page.locator("[data-view='plan']").click();page.locator("#work-type-filter").selectOption("이전 분류");assertEquals(1,page.locator(".selectable-task").count());
        page.locator("[data-select-task='local']").check();page.locator("#bulk-group").click();page.locator("#bulk-work-type").selectOption("버그 수정");page.locator("#group-form [type='submit']").click();page.waitForCondition(()->groupUpdates.size()==1);assertEquals("버그 수정",Json.text(groupUpdates.getFirst(),"workType"));
    }

    @Test void taskSearchSupportsKoreanCompositionKeyboardAndSavingTheActualTaskId() {
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.createArrayNode());
        ((ArrayNode)state.path("tasks")).add(task("duplicate","CT-77","CI 보고서 검토"));page.reload();openPreviousReview();page.locator("#add-previous-work").click();
        Locator search=page.getByRole(AriaRole.COMBOBOX,new Page.GetByRoleOptions().setName("기존 할 일 선택").setExact(true));
        search.fill("ct-77");assertEquals(2,page.locator(".task-picker-popup [role=option]").count());search.press("Enter");
        assertEquals("duplicate",page.locator("#past-work-task").inputValue());assertEquals("CI 보고서 검토",page.locator("#past-work-title").inputValue());assertEquals(0,addedPastWork.size());
        search.fill("없는 업무");assertTrue(page.locator(".task-picker-empty").isVisible());search.press("Escape");assertTrue(page.locator("#modal").isVisible());assertEquals("CT-77 CI 보고서 검토",search.inputValue());
        search.evaluate("el=>{el.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}));el.value='한글';el.dispatchEvent(new InputEvent('input',{bubbles:true,isComposing:true}));el.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:'한글'}));}");
        assertTrue(page.getByRole(AriaRole.OPTION,new Page.GetByRoleOptions().setName("한글 검색 확인").setExact(true)).isVisible());assertEquals("한글",search.inputValue());page.waitForCondition(()->search.getAttribute("aria-activedescendant")!=null);search.press("Enter");assertEquals("local",page.locator("#past-work-task").inputValue());
        page.locator("#past-work-form [type='submit']").click();page.waitForCondition(()->addedPastWork.size()==1);assertEquals("local",Json.text(addedPastWork.getFirst(),"taskId"));
    }
    @Test void linkingSearchPreservesSuggestedTaskAndShowsJiraOnlyForNewWork() throws Exception {
        state.put("previousWorkDate","2026-11-05");state.set("previousWork",Json.MAPPER.valueToTree(List.of(Json.obj("workId","session:source","title","워크플로우 개선 및 intent 구조화","suggestedTaskId","jira:CT-42","outcome","progress"))));
        ((ArrayNode)state.path("tasks")).add(task("long","CT-99","긴 업무 제목 "+"VeryLongUnbrokenIssueTitle".repeat(18)));page.reload();openPreviousReview();page.locator("[data-link-work='session:source']").click();
        assertEquals("CT-42 CI 보고서 검토",page.locator("#link-task-search").inputValue());assertFalse(page.locator("#new-linked-task").isVisible());
        Locator search=page.getByRole(AriaRole.COMBOBOX,new Page.GetByRoleOptions().setName("연결할 업무").setExact(true));search.fill("CT-99");
        for(int width:List.of(390,660)){page.setViewportSize(width,844);assertTrue((Boolean)page.locator("#modal").evaluate("el=>el.scrollWidth<=el.clientWidth+1"));}
        String output=System.getProperty("work.ui.picker.screenshots","");if(!output.isBlank()){Path dir=Files.createDirectories(Path.of(output));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("task-search.png")));}
        search.press("Escape");search.click();page.getByRole(AriaRole.OPTION,new Page.GetByRoleOptions().setName("새 업무로 등록 · 활동 제목 사용").setExact(true)).click();assertTrue(page.locator("#link-jira").isVisible());
        assertTrue(page.locator("#new-linked-task").boundingBox().y>=page.locator(".task-picker-control").boundingBox().y+page.locator(".task-picker-control").boundingBox().height+16);
        if(!output.isBlank())page.screenshot(new Page.ScreenshotOptions().setPath(Path.of(output).resolve("new-work-link.png")));
        search.fill("CT-42");search.press("Enter");assertFalse(page.locator("#link-jira").isVisible());page.locator("#work-link-form [type='submit']").click();page.waitForCondition(()->workLinks.size()==1);
        assertEquals("jira:CT-42",Json.text(workLinks.getFirst(),"taskId"));assertFalse(workLinks.getFirst().path("create").asBoolean());
    }
    @Test void activityTaskSearchUsesIssueKeysAndCandidateSelectionKeepsThePickerInSync() {
        page.evaluate("()=>openForm('activity')");page.locator("#field-title").fill("별도 활동");
        page.getByRole(AriaRole.COMBOBOX,new Page.GetByRoleOptions().setName("업무에 연결 · 선택 사항")).fill("ct-42");page.getByRole(AriaRole.OPTION,new Page.GetByRoleOptions().setName("CT-42 CI 보고서 검토").setExact(true)).click();
        page.locator("#record-form [type='submit']").click();page.waitForCondition(()->savedActivities.size()==1);assertEquals("jira:CT-42",Json.text(savedActivities.getFirst(),"taskId"));
        pastWorkCandidates.add(Json.obj("workId","candidate","taskId","jira:CT-42","title","실제 세션 제목","evidence",Json.obj("messageCount",20)));
        page.locator(".review-summary").click();page.locator("#add-previous-work").click();page.locator("[data-choose-past-work='candidate']").click();
        assertEquals("CT-42 CI 보고서 검토",page.locator("#past-work-task-search").inputValue());assertEquals("실제 세션 제목",page.locator("#past-work-title").inputValue());
        page.locator("#reset-past-work").click();assertEquals("",page.locator("#past-work-task").inputValue());assertEquals("직접 입력 또는 선택한 작업 기록",page.locator("#past-work-task-search").inputValue());
    }

    @Test void mergedTaskAliasesKeepBrowserDraftHoursAndShowConflictsForReview() {
        state.set("taskAliases",Json.MAPPER.valueToTree(List.of(Json.obj("id","jira:CT-42","taskId","local"))));
        state.set("worklogCandidates",Json.MAPPER.valueToTree(List.of(Json.obj("date","2026-11-06","workId","local","taskId","local","title","병합한 업무","jiraKey","CT-42"))));
        page.evaluate("value=>localStorage.setItem('work-agent.worklog-editor:2026-11-06',JSON.stringify(value))",List.of(Map.of("workId","jira:CT-42","taskId","jira:CT-42","title","기존 초안","jiraKey","CT-42","duration","2h 30m","marker","original-marker")));
        state.set("taskMergeConflicts",Json.MAPPER.valueToTree(List.of(Json.obj("jiraKey","CT-77","message","CT-77의 업무 묶음 설정이 다릅니다. 확인 후 연결하세요."))));
        page.reload();page.locator("[data-view='worklog']").click();assertEquals("2h 30m",page.locator(".log-duration").inputValue());assertEquals("local",page.locator(".worklog-input-row[data-work-id]").getAttribute("data-work-id"));
        assertEquals(0,page.locator("[data-add-worklog-work='local']").count());page.locator("#worklog-form [type='submit']").click();page.waitForCondition(()->savedWorklogs.size()==1);
        assertEquals("local",Json.text(savedWorklogs.getFirst().path("items").get(0),"taskId"));assertEquals("original-marker",Json.text(savedWorklogs.getFirst().path("items").get(0),"marker"));
        page.locator("[data-view='plan']").click();assertTrue(page.getByRole(AriaRole.ALERT).textContent().contains("CT-77"));
    }

    @Test void googleCalendarFormSupportsAllDayTimedEditsAndConfirmedDeletion() throws Exception {
        page.reload();page.locator("[data-open='meeting']").click();assertEquals("",page.locator("#field-start").inputValue());assertTrue(page.locator("#field-end").evaluate("el=>el.required").equals(true));
        page.locator("#field-title").fill("서현지 휴가");page.locator("#meeting-all-day").check();assertFalse(page.locator("#meeting-times").isVisible());
        page.locator("#field-date").fill("2026-11-06");page.locator("#field-endDate").fill("2026-11-06");
        String screenshot=System.getProperty("work.ui.calendar.screenshots","");if(!screenshot.isBlank()){Path dir=Files.createDirectories(Path.of(screenshot));page.setViewportSize(390,844);assertTrue((Boolean)page.locator("#modal").evaluate("el=>el.scrollWidth<=el.clientWidth+1"));page.screenshot(new Page.ScreenshotOptions().setPath(dir.resolve("all-day-form.png")));page.setViewportSize(1440,1000);}
        page.locator("#record-form [type='submit']").click();page.waitForCondition(()->calendarSaves.size()==1);
        assertTrue(calendarSaves.getFirst().path("allDay").asBoolean());assertFalse(calendarSaves.getFirst().has("start"));assertFalse(Json.text(calendarSaves.getFirst(),"requestId").isBlank());
        page.locator("[data-edit-meeting='calendar:new']").waitFor();assertTrue(page.locator(".schedule-row time").textContent().contains("종일"));assertEquals("https://calendar.google.com/calendar/event?eid=google-event",page.locator(".schedule-row a").getAttribute("href"));
        page.locator("[data-edit-meeting='calendar:new']").click();assertTrue(page.locator("#meeting-all-day").isChecked());page.locator("#meeting-all-day").uncheck();
        page.locator("#field-start").fill("2026-11-06T13:00");page.locator("#field-end").fill("2026-11-06T18:00");page.locator("#record-form [type='submit']").click();page.waitForCondition(()->calendarSaves.size()==2);
        assertEquals("update",Json.text(calendarSaves.get(1),"operation"));assertEquals("2026-11-06T13:00:00+09:00",Json.text(calendarSaves.get(1),"start"));assertEquals("v2",Json.text(calendarSaves.get(1),"etag"));
        page.onDialog(Dialog::accept);page.locator("[data-delete-meeting='calendar:new']").click();page.waitForCondition(()->calendarDeletes.size()==1);assertEquals("calendar:new",Json.text(calendarDeletes.getFirst(),"id"));page.waitForCondition(()->page.locator(".schedule-row").count()==0);
    }
    @Test void failedGoogleSaveKeepsTheFormAndRequestIdentityAndReadOnlyCacheIsClearlyMarked() {
        calendarSaveFails=true;page.reload();page.locator("[data-open='meeting']").click();page.locator("#field-title").fill("외부 등록 실패");page.locator("#meeting-all-day").check();
        page.locator("#record-form [type='submit']").click();page.waitForCondition(()->calendarSaves.size()==1);assertTrue(page.locator("#modal").isVisible());assertEquals(0,state.path("meetings").size());page.waitForCondition(()->!page.locator("#record-form [type='submit']").isDisabled());
        page.locator("#record-form [type='submit']").click();page.waitForCondition(()->calendarSaves.size()==2);assertEquals(Json.text(calendarSaves.getFirst(),"requestId"),Json.text(calendarSaves.get(1),"requestId"));page.locator("#close-modal").click();
        calendarReadOnly=true;state.set("meetings",Json.MAPPER.valueToTree(List.of(Json.obj("id","calendar:readonly","googleEventId","remote","title","Google 조회 일정","start","2026-11-06T00:00:00+09:00","end","2026-11-07T00:00:00+09:00","allDay",true,"calendarUrl","https://calendar.google.com/calendar/event?eid=remote"))));
        state.set("sync",Json.MAPPER.valueToTree(List.of(Json.obj("id","calendar","ok",false))));page.reload();page.locator(".schedule-row").waitFor();assertEquals(0,page.locator("[data-edit-meeting]").count());assertEquals(0,page.locator("[data-delete-meeting]").count());assertEquals(0,page.locator("[data-open='meeting']").count());assertTrue(page.locator("#content").textContent().contains("이전 조회 결과"));
    }

}

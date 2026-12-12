package demo;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class LearningApplication {
    private final JdbcTemplate db;

    public LearningApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(LearningApplication.class, args); }

    record Learner(String nickname) {}
    record Course(String title, String description, String price, int pointPrice) {}
    record Lesson(long courseId, String title, String kind, String content, String mediaUrl) {}
    record Resource(long courseId, String title, String content) {}
    record Order(long learnerId, String method) {}

    @GetMapping("/learners")
    List<Map<String, Object>> learners() {
        return db.queryForList("SELECT id,nickname,points FROM learners ORDER BY id");
    }

    @PostMapping("/learners")
    @ResponseStatus(HttpStatus.CREATED)
    void addLearner(@RequestBody Learner input) {
        db.update("INSERT INTO learners (nickname) VALUES (?)", required(input.nickname(), "昵称", 80));
    }

    @GetMapping("/courses")
    List<Map<String, Object>> courses() {
        return db.queryForList("SELECT * FROM courses ORDER BY id DESC");
    }

    @PostMapping("/courses")
    @ResponseStatus(HttpStatus.CREATED)
    void addCourse(@RequestBody Course input) {
        if (input.pointPrice() < 0) throw error(HttpStatus.BAD_REQUEST, "兑课积分不能为负");
        db.update("INSERT INTO courses (title,description,price,point_price) VALUES (?,?,?,?)",
            required(input.title(), "课程标题", 150), required(input.description(), "课程简介", 2000),
            price(input.price()), input.pointPrice());
    }

    @PutMapping("/courses/{id}")
    void editCourse(@PathVariable long id, @RequestBody Course input) {
        if (input.pointPrice() < 0) throw error(HttpStatus.BAD_REQUEST, "兑课积分不能为负");
        affected(db.update("UPDATE courses SET title=?,description=?,price=?,point_price=? WHERE id=?",
            required(input.title(), "课程标题", 150), required(input.description(), "课程简介", 2000),
            price(input.price()), input.pointPrice(), id));
    }

    @GetMapping("/catalog/{module}")
    List<Map<String, Object>> catalog(@PathVariable String module) {
        return db.queryForList("SELECT * FROM " + catalogTable(module) + " ORDER BY id DESC");
    }

    @PostMapping("/lessons")
    @ResponseStatus(HttpStatus.CREATED)
    void addLesson(@RequestBody Lesson input) {
        db.update("INSERT INTO lessons (course_id,title,kind,content,media_url) VALUES (?,?,?,?,?)", lessonValues(input));
    }

    @PutMapping("/lessons/{id}")
    void editLesson(@PathVariable long id, @RequestBody Lesson input) {
        var values = java.util.Arrays.copyOf(lessonValues(input), 6);
        values[5] = id;
        affected(db.update("UPDATE lessons SET title=?,kind=?,content=?,media_url=? WHERE course_id=? AND id=?",
            values[1], values[2], values[3], values[4], values[0], id));
    }

    @PostMapping("/resources")
    @ResponseStatus(HttpStatus.CREATED)
    void addResource(@RequestBody Resource input) {
        db.update("INSERT INTO resources (course_id,title,content) VALUES (?,?,?)", input.courseId(),
            required(input.title(), "资料标题", 150), required(input.content(), "资料正文", 6000));
    }

    @PutMapping("/resources/{id}")
    void editResource(@PathVariable long id, @RequestBody Resource input) {
        affected(db.update("UPDATE resources SET title=?,content=? WHERE course_id=? AND id=?",
            required(input.title(), "资料标题", 150), required(input.content(), "资料正文", 6000), input.courseId(), id));
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String module, @PathVariable long id) {
        String table = module.equals("courses") ? module : catalogTable(module);
        affected(db.update("DELETE FROM " + table + " WHERE id=?", id));
    }

    @PostMapping("/courses/{id}/orders")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void order(@PathVariable long id, @RequestBody Order input) {
        Map<String, Object> learner = row("SELECT points FROM learners WHERE id=? FOR UPDATE", input.learnerId(), "学员不存在");
        Map<String, Object> course = row("SELECT * FROM courses WHERE id=?", id, "课程不存在");
        if (hasCourse(input.learnerId(), id)) throw error(HttpStatus.CONFLICT, "该课程已开通");
        int points = 0;
        BigDecimal money = BigDecimal.ZERO;
        if ("POINTS".equals(input.method())) {
            points = ((Number) course.get("point_price")).intValue();
            if (points == 0) throw error(HttpStatus.CONFLICT, "该课程不支持积分兑换");
            if (((Number) learner.get("points")).intValue() < points) throw error(HttpStatus.CONFLICT, "积分不足");
            points(input.learnerId(), -points, "兑换课程 " + course.get("title"));
        } else if ("SIMULATED".equals(input.method())) {
            money = (BigDecimal) course.get("price");
        } else {
            throw error(HttpStatus.BAD_REQUEST, "请选择模拟购买或积分兑换");
        }
        db.update("INSERT INTO course_orders (learner_id,course_id,method,money_paid,points_paid) VALUES (?,?,?,?,?)",
            input.learnerId(), id, input.method(), money, points);
    }

    @GetMapping("/orders")
    List<Map<String, Object>> orders(@RequestParam long learner) {
        return db.queryForList("""
            SELECT o.*, c.title FROM course_orders o JOIN courses c ON c.id=o.course_id
            WHERE o.learner_id=? ORDER BY o.id DESC
            """, learner);
    }

    @GetMapping("/points")
    List<Map<String, Object>> pointHistory(@RequestParam long learner) {
        return db.queryForList("SELECT * FROM point_entries WHERE learner_id=? ORDER BY id DESC", learner);
    }

    @GetMapping("/courses/{id}/study")
    Map<String, Object> study(@PathVariable long id, @RequestParam long learner) {
        requireCourse(learner, id);
        var lessons = db.queryForList("""
            SELECT l.*, CASE WHEN c.lesson_id IS NULL THEN FALSE ELSE TRUE END AS completed
            FROM lessons l LEFT JOIN completions c ON c.lesson_id=l.id AND c.learner_id=?
            WHERE l.course_id=? ORDER BY l.id
            """, learner, id);
        return Map.of("lessons", lessons, "resources", db.queryForList("SELECT * FROM resources WHERE course_id=? ORDER BY id", id));
    }

    @PostMapping("/lessons/{id}/complete")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void complete(@PathVariable long id, @RequestParam long learner) {
        row("SELECT id FROM learners WHERE id=? FOR UPDATE", learner, "学员不存在");
        var lesson = row("SELECT course_id,title FROM lessons WHERE id=?", id, "课时不存在");
        requireCourse(learner, ((Number) lesson.get("course_id")).longValue());
        if (db.queryForObject("SELECT COUNT(*) FROM completions WHERE learner_id=? AND lesson_id=?", Long.class, learner, id) > 0) {
            throw error(HttpStatus.CONFLICT, "该课时已完成，不能重复领取积分");
        }
        db.update("INSERT INTO completions (learner_id,lesson_id) VALUES (?,?)", learner, id);
        points(learner, 10, "完成课时 " + lesson.get("title"));
    }

    @GetMapping("/resources/{id}/download")
    ResponseEntity<byte[]> download(@PathVariable long id, @RequestParam long learner) {
        var resource = row("SELECT * FROM resources WHERE id=?", id, "资料不存在");
        requireCourse(learner, ((Number) resource.get("course_id")).longValue());
        String title = ((String) resource.get("title")).replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]", "_");
        return ResponseEntity.ok().contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(title + ".txt", StandardCharsets.UTF_8).build().toString())
            .body(((String) resource.get("content")).getBytes(StandardCharsets.UTF_8));
    }

    private Object[] lessonValues(Lesson input) {
        if (!"TEXT".equals(input.kind()) && !"VIDEO".equals(input.kind())) {
            throw error(HttpStatus.BAD_REQUEST, "请选择图文或视频课时");
        }
        boolean video = input.kind().equals("VIDEO");
        String url = video || (input.mediaUrl() != null && !input.mediaUrl().isBlank()) ? media(input.mediaUrl()) : null;
        return new Object[]{input.courseId(), required(input.title(), "课时标题", 150), input.kind(),
            required(input.content(), "课时内容", 6000), url};
    }

    private String media(String value) {
        String url = required(value, "媒体直链", 1000);
        try {
            URI uri = URI.create(url);
            if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getUserInfo() == null) return url;
        } catch (IllegalArgumentException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "媒体须使用 HTTP 或 HTTPS 直链");
    }

    private boolean hasCourse(long learner, long course) {
        return db.queryForObject("SELECT COUNT(*) FROM course_orders WHERE learner_id=? AND course_id=?",
            Long.class, learner, course) > 0;
    }

    private void requireCourse(long learner, long course) {
        if (!hasCourse(learner, course)) throw error(HttpStatus.FORBIDDEN, "请先开通该课程");
    }

    private void points(long learner, int change, String description) {
        db.update("UPDATE learners SET points=points+? WHERE id=?", change, learner);
        db.update("INSERT INTO point_entries (learner_id,amount,description) VALUES (?,?,?)", learner, change, description);
    }

    private String catalogTable(String module) {
        return switch (module) {
            case "lessons", "resources" -> module;
            default -> throw error(HttpStatus.NOT_FOUND, "目录不存在");
        };
    }

    private Map<String, Object> row(String sql, long id, String message) {
        var rows = db.queryForList(sql, id);
        if (rows.isEmpty()) throw error(HttpStatus.NOT_FOUND, message);
        return rows.get(0);
    }

    private String required(String value, String label, int limit) {
        if (value != null && !value.isBlank() && value.strip().length() <= limit) return value.strip();
        throw error(HttpStatus.BAD_REQUEST, label + "长度应在 1 到 " + limit + " 之间");
    }

    private BigDecimal price(String value) {
        if (value != null && value.matches("[0-9]{1,10}(\\.[0-9]{1,2})?")) return new BigDecimal(value);
        throw error(HttpStatus.BAD_REQUEST, "模拟价格须为非负金额，最多两位小数");
    }

    private void affected(int count) {
        if (count == 0) throw error(HttpStatus.NOT_FOUND, "记录不存在或所属课程不匹配");
    }

    private ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> problem(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() { return Map.of("error", "昵称或标题重复、课程不存在，或记录仍被引用"); }
}

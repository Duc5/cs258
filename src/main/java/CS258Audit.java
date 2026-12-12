import java.sql.*;
import java.time.LocalDateTime;
import java.util.Arrays;

/** Development-only integration checks. Run on a freshly reset coursework test database. */
public class CS258Audit {
    private static Connection conn;
    private static int a, b, c, rock;
    private static final String V1 = "CS258 Audit Venue 1", V2 = "CS258 Audit Venue 2";
    private static final LocalDateTime BASE = LocalDateTime.of(2040, 1, 1, 18, 0);

    public static void main(String[] args) throws Exception {
        try (Connection connection = GigSystem.getSocketConnection()) {
            if (connection == null) throw new AssertionError("Database connection failed");
            conn = connection;
            check(scalar("SELECT COUNT(*) FROM gig").equals("50"), "fresh testbig.sql required");
            a = newAct("CS258 Audit A", "Music");
            b = newAct("CS258 Audit B", "Music");
            c = newAct("CS258 Audit C", "Music");
            rock = newAct("CS258 Audit Rock", "Rock");
            update("INSERT INTO venue(venuename,hirecost,capacity) VALUES (?,0,2),(?,0,2)", V1, V2);
            creationRejections();
            bookingAndPartialCancellation();
            fallbackCancellation();
            travelFallback();
            callerTransaction();
            triggerUpdates();
            System.out.println("ALL ADDITIONAL AUDIT CHECKS PASSED");
        }
    }

    private static void creationRejections() throws Exception {
        LocalDateTime s = BASE;
        reject("overlap", V1, 40, p(a,s,0,60), p(b,s,45,30));
        reject("short interval", V1, 40, p(a,s,0,30), p(b,s,40,60));
        reject("long interval", V1, 40, p(a,s,0,30), p(b,s,61,60));
        reject("duration below 15", V1, 40, p(a,s,0,14), p(b,s,14,60));
        reject("duration above 90", V1, 40, p(a,s,0,91));
        reject("consecutive same act", V1, 40, p(a,s,0,30), p(a,s,30,30));
        reject("inconsistent fees", V1, 40, p(a,s,0,30), p(b,s,30,30),
                new ActPerformanceDetails(a, 201, s.plusMinutes(60), 30));
        reject("short gig", V1, 40, p(a,s,0,59));
        reject("zero adult price", V1, 0, p(a,s,0,60));
        reject("unknown act", V1, 40, p(Integer.MAX_VALUE,s,0,60));
        reject("unknown venue", "CS258 non-existent venue", 40, p(a,s,0,60));
        reject("negative fee", V1, 40, new ActPerformanceDetails(a,-1,s,60));
        reject("rock curfew", V1, 40, p(rock,s.withHour(22),0,61));
        reject("general curfew", V1, 40, p(a,s.withHour(23).withMinute(59),0,62));
        reject("before opening", V1, 40, p(a,s.withHour(8).withMinute(59),0,60));
        System.out.println("PASS: invalid Task 2 inputs leave all six relations unchanged");
    }

    private static void bookingAndPartialCancellation() throws Exception {
        LocalDateTime s = BASE.plusDays(1);
        // Intentionally unordered, with a conflicting gigStart argument.
        int id = create("partial", V1, s.plusHours(2), p(c,s,90,60), p(a,s,60,30), p(b,s,30,30), p(a,s,0,30));
        equal("[[CS258 Audit A, 18:00, 18:30], [CS258 Audit B, 18:30, 19:00], [CS258 Audit A, 19:00, 19:30], [CS258 Audit C, 19:30, 20:30]]", rows(GigSystem.task1(conn,id)), "unordered input");
        reject("venue turnaround", V1, 40, p(rock,s.plusHours(4),0,60));
        update("INSERT INTO gig_ticket(gigid,pricetype,price) VALUES (?,'F',0)", id);
        String before = snapshot();
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","X");
        equal(before,snapshot(),"unknown ticket type");
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","F");
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","A");
        equal("2",scalar("SELECT COUNT(*) FROM ticket WHERE gigid=?",id),"last available seat");
        equal("40",scalar("SELECT SUM(cost) FROM ticket WHERE gigid=?",id),"free and paid ticket costs");
        before = snapshot();
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","A");
        equal(before,snapshot(),"oversell rejected");
        equal("[[CS258 Audit B, 18:00, 18:30], [CS258 Audit C, 18:30, 19:30]]", rows(GigSystem.task4(conn,id,"CS258 Audit A")), "multiple removed sets and reused timestamps");
        equal("G",scalar("SELECT gigstatus FROM gig WHERE gigid=?",id),"successful partial cancellation remains active");
        equal("2",scalar("SELECT COUNT(*) FROM ticket WHERE gigid=?",id),"partial cancellation preserves tickets");
        equal("40",scalar("SELECT SUM(cost) FROM ticket WHERE gigid=?",id),"partial cancellation preserves costs");
        check(conn.getAutoCommit(),"autocommit restored");
        System.out.println("PASS: unordered Task 2, free tickets, overselling and multiple-set Task 4 rescheduling");
    }

    private static void fallbackCancellation() throws Exception {
        LocalDateTime s = BASE.plusDays(2);
        int id = create("interval fallback", V1, s, p(b,s,0,30), p(a,s,50,30), p(c,s,100,60));
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","A");
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","A");
        String lineUp = rows(GigSystem.task1(conn,id));
        equal("[[Audit Customer, audit@example.test]]",rows(GigSystem.task4(conn,id,"CS258 Audit A")),"fallback deduplicated customer");
        equal(lineUp,rows(GigSystem.task1(conn,id)),"fallback restores original schedule");
        equal("C",scalar("SELECT gigstatus FROM gig WHERE gigid=?",id),"40-minute interval cancels gig");
        equal("0",scalar("SELECT SUM(cost) FROM ticket WHERE gigid=?",id),"refund all tickets");
        equal("40",scalar("SELECT price FROM gig_ticket WHERE gigid=? AND pricetype='A'",id),"advertised fare preserved");
        equal("[[Audit Customer, audit@example.test]]",rows(GigSystem.task4(conn,id,"CS258 Audit A")),"already cancelled");
        String before = snapshot();
        GigSystem.task3(conn,id,"Audit Customer","audit@example.test","A");
        equal(before,snapshot(),"cancelled gig cannot sell tickets");
        System.out.println("PASS: merged intervals cause rollback, cancellation and deduplicated refunds");
    }

    private static void travelFallback() throws Exception {
        LocalDateTime s = BASE.plusDays(3);
        create("travel prior", V2, s.minusMinutes(90), p(c,s.minusMinutes(90),0,60));
        reject("travel gap", V1, 40, p(c,s,0,60));
        int id = create("travel fallback", V1, s, p(a,s,0,60), p(c,s,60,60));
        String lineUp = rows(GigSystem.task1(conn,id));
        String[][] output = GigSystem.task4(conn,id,"CS258 Audit A");
        check(output == null || output.length == 0,"no affected customers");
        equal("C",scalar("SELECT gigstatus FROM gig WHERE gigid=?",id),"travel conflict causes cancellation");
        equal(lineUp,rows(GigSystem.task1(conn,id)),"travel conflict restores original schedule");
        System.out.println("PASS: cross-venue travel validation and fallback");
    }

    private static void callerTransaction() throws Exception {
        LocalDateTime s = BASE.plusDays(4);
        String before = snapshot();
        conn.setAutoCommit(false);
        try {
            newAct("CS258 Audit Uncommitted", "Music");
            int id = create("caller transaction", V1, s, p(a,s,0,30), p(b,s,30,60));
            GigSystem.task3(conn,id,"Audit Customer","audit@example.test","A");
            equal("1",scalar("SELECT COUNT(*) FROM ticket WHERE gigid=?",id),"caller-owned ticket booking");
            reject("caller invalid", V2, 0, p(c,s,0,60));
            equal("[[CS258 Audit B, 18:00, 19:00]]",rows(GigSystem.task4(conn,id,"CS258 Audit A")),"caller-owned reschedule");
            check(!conn.getAutoCommit(),"caller transaction still open");
            equal("1",scalar("SELECT COUNT(*) FROM act WHERE actname='CS258 Audit Uncommitted'"),"unrelated work retained");
        } finally {
            conn.rollback();
            conn.setAutoCommit(true);
        }
        equal(before,snapshot(),"caller rollback removes all uncommitted work");
        System.out.println("PASS: caller-owned transaction preservation");
    }

    private static void triggerUpdates() throws Exception {
        LocalDateTime late = BASE.plusDays(5).withHour(23).withMinute(30);
        int id = create("late music", V1, late, p(a,late,0,60));
        equal("[[CS258 Audit A, 23:30, 00:30]]",rows(GigSystem.task1(conn,id)),"midnight timestamps");
        String before = snapshot();
        rejectDirect("genre change", "UPDATE act SET genre='Rock' WHERE actid=?", a);
        equal(before,snapshot(),"invalid genre update rolled back");
        rejectDirect("capacity change", "UPDATE venue SET capacity=1 WHERE venuename=?", V1);
        equal(before,snapshot(),"invalid capacity update rolled back");
        System.out.println("PASS: shared trigger dispatch on act and venue tables");
    }

    private static void rejectDirect(String name,String sql,Object value) throws Exception {
        try { update(sql,value); } catch (SQLException e) {
            equal("23514",e.getSQLState(),name+" SQLSTATE"); return;
        }
        throw new AssertionError(name+" unexpectedly succeeded");
    }
    private static ActPerformanceDetails p(int act, LocalDateTime s, int offset, int duration) {
        return new ActPerformanceDetails(act,200,s.plusMinutes(offset),duration);
    }
    private static int create(String name,String venue,LocalDateTime start,ActPerformanceDetails... sets) throws Exception {
        String title = "CS258 Audit "+name;
        GigSystem.task2(conn,venue,title,start,40,sets);
        return Integer.parseInt(scalar("SELECT gigid FROM gig WHERE gigtitle=?",title));
    }
    private static void reject(String name,String venue,int price,ActPerformanceDetails... sets) throws Exception {
        String before = snapshot();
        boolean mode = conn.getAutoCommit();
        GigSystem.task2(conn,venue,"CS258 Audit Invalid "+name,BASE,price,sets);
        equal(before,snapshot(),name+" rollback");
        check(conn.getAutoCommit()==mode,name+" transaction mode preserved");
    }
    private static int newAct(String name,String genre) throws Exception {
        return Integer.parseInt(scalar("INSERT INTO act(actname,genre,standardfee) VALUES (?,?,200) RETURNING actid",name,genre));
    }
    private static String snapshot() throws Exception {
        return scalar("""
            SELECT JSONB_BUILD_ARRAY(
                (SELECT JSONB_AGG(a ORDER BY actid) FROM act a),
                (SELECT JSONB_AGG(v ORDER BY venueid) FROM venue v),
                (SELECT JSONB_AGG(g ORDER BY gigid) FROM gig g),
                (SELECT JSONB_AGG(p ORDER BY gigid,ontime) FROM act_gig p),
                (SELECT JSONB_AGG(f ORDER BY gigid,pricetype) FROM gig_ticket f),
                (SELECT JSONB_AGG(t ORDER BY ticketid) FROM ticket t))
            """);
    }
    private static String scalar(String sql,Object... params) throws Exception {
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            bind(stmt,params);
            try (ResultSet rs = stmt.executeQuery()) {
                check(rs.next(),"expected row: "+sql);
                return rs.getString(1);
            }
        }
    }
    private static void update(String sql,Object... params) throws Exception {
        try (PreparedStatement stmt = conn.prepareStatement(sql)) { bind(stmt,params); stmt.executeUpdate(); }
    }
    private static void bind(PreparedStatement stmt,Object[] params) throws SQLException {
        for(int i=0;i<params.length;i++) stmt.setObject(i+1,params[i]);
    }
    private static String rows(String[][] values) { return Arrays.deepToString(values); }
    private static void equal(String expected,String actual,String label) {
        check(expected.equals(actual),label+"; expected "+expected+", got "+actual);
    }
    private static void check(boolean condition,String message) {
        if (!condition) throw new AssertionError(message);
    }
}

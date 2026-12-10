import java.util.Date;
import java.net.ConnectException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.SimpleDateFormat;

import java.util.Arrays;
import java.util.Random;
import java.util.GregorianCalendar;

import java.time.LocalDateTime;
public class GigTester {
    public static void main(String[] args) throws SQLException{
        if(args.length > 0){
            if(args[0].equals("reset")){
                //Using the same seednum will generate consistent 'random' data. 
                //Run the script with a different test number to change the data
                //Or leave as -1 to get 'random' data
                int rSeed = -1;
                if(args.length > 1){
                    try {
                        rSeed = Integer.parseInt(args[1]);
                    } catch (Exception e) {
                        System.err.println("Setting data to random seed");
                        rSeed = -1;
                    }
                }
                generateTestDataMain(rSeed);
            }
            if(args[0].equals("test")){
                String warning = "WARNING: These tests have NOT been fully implemented, it is up to you to read them and check the logic\n"
                + "WARNING: Please note that tests 1-6 are based on testbig.sql, tests 7 and 8 are based on testsmall.sql";
                System.out.println(warning);
                System.err.println(warning);
                if(args.length > 1){
                    int test = Integer.parseInt(args[1]);
                    switch(test){
                        case 1:
                            System.out.println("Test 1 status: " + testTask1());
                            break;
                        case 2:
                            // Check rejection before inserting the valid gig for the same venue and date.
                            System.out.println("Test 2 status: " + (testTask2Invalid() && testTask2()));
                            break;
                        case 3:
                            System.out.println("Test 3 status: " + testTask3());
                            break;
                        case 4:
                            System.out.println("Test 4 status: " + testTask4());
                            break;
                        case 5:
                            System.out.println("Test 5 status: " + testTask5());
                            break;
                        case 6:
                            System.out.println("Test 6 status: " + testTask6());
                            break;
                        case 7:
                            System.out.println("Test 7 status: " + testTask7());
                            break;
                        case 8:
                            System.out.println("Test 8 status: " + testTask8());
                            break;
                    }
                }
            }
        }
    }

    public static boolean testTask1(){
        Connection conn = GigSystem.getSocketConnection();
        String[][] out = GigSystem.task1(conn,11);
        String[] gigacts = {"ViewBee 40", "The Where", "The Selecter"};
        String[] ontime = {"18:00", "19:00", "20:25"};
        String[] offtime = {"18:45","20:10", "21:25"};
        try {
            if(out.length != gigacts.length){
                throw new TestFailedException("Length " + out.length,"Length " + gigacts.length);
            }
            if(out[0].length != 3){
                throw new TestFailedException("Columns " + out[0].length, "3");
            }
            for(int i = 0; i < out.length; i++){
                checkValues(out[i][0],gigacts[i]);
                checkValues(out[i][1],ontime[i]);
                checkValues(out[i][2],offtime[i]);
            }
            conn.close();            
        } catch (Exception e) {
            e.printStackTrace();
            try{
                conn.close();
            }catch(Exception e2){
                e2.printStackTrace();
            }
            return false;
        }

        return true;
    }
    
    public static boolean testTask2() {
        String title = "The November Party";
        LocalDateTime start = LocalDateTime.of(2021, 11, 2, 20, 0);
        String gigQuery = """
            SELECT gigid, venuename, gigdatetime, gigstatus
            FROM gig JOIN venue USING (venueid)
            WHERE gigtitle = ? AND gigdatetime = ?
            """;
        String scheduleQuery = """
            SELECT actid, actgigfee, ontime, duration
            FROM act_gig WHERE gigid = ? ORDER BY ontime
            """;

        try (Connection conn = GigSystem.getSocketConnection()) {
            checkValues(task2Counts(conn), "6,8,50,105,50,40");
            GigSystem.task2(conn, venues[3], title, start, 40, novemberLineUp(start, false));
            checkValues(task2Counts(conn), "6,8,51,108,51,40");

            int gigID;
            try (PreparedStatement stmt = conn.prepareStatement(gigQuery)) {
                stmt.setString(1, title);
                stmt.setObject(2, start);
                try (ResultSet rs = stmt.executeQuery()) {
                    checkValues(String.valueOf(rs.next()), "true");
                    gigID = rs.getInt("gigid");
                    checkValues(rs.getString("venuename"), venues[3]);
                    checkValues(rs.getObject("gigdatetime", LocalDateTime.class).toString(), start.toString());
                    checkValues(rs.getString("gigstatus"), "G");
                    checkValues(String.valueOf(rs.next()), "false");
                }
            }

            String[][] performances = {
                {"3", "20000", "2021-11-02 20:00:00", "30"},
                {"4", "30000", "2021-11-02 20:30:00", "40"},
                {"6", "10000", "2021-11-02 21:30:00", "20"}
            };
            try (PreparedStatement stmt = conn.prepareStatement(scheduleQuery)) {
                stmt.setInt(1, gigID);
                try (ResultSet rs = stmt.executeQuery()) {
                    checkValues(Arrays.deepToString(GigSystem.convertResultToStrings(rs)),
                                Arrays.deepToString(performances));
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT pricetype, price FROM gig_ticket WHERE gigid = ?")) {
                stmt.setInt(1, gigID);
                try (ResultSet rs = stmt.executeQuery()) {
                    checkValues(Arrays.deepToString(GigSystem.convertResultToStrings(rs)), "[[A, 40]]");
                }
            }

            String[][] lineUp = {
                {"Join Division", "20:00", "20:30"},
                {"The Selecter", "20:30", "21:10"},
                {"ViewBee 40", "21:30", "21:50"}
            };
            checkValues(Arrays.deepToString(GigSystem.task1(conn, gigID)), Arrays.deepToString(lineUp));
            checkValues(String.valueOf(conn.getAutoCommit()), "true");
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    public static boolean testTask2Invalid() {
        LocalDateTime start = LocalDateTime.of(2021, 11, 2, 20, 0);
        try (Connection conn = GigSystem.getSocketConnection();
             Connection observer = GigSystem.getSocketConnection()) {
            checkValues(task2Counts(observer), "6,8,50,105,50,40");
            String before = task2Snapshot(observer);
            GigSystem.task2(conn, venues[3], "The November Party", start, 40, novemberLineUp(start, true));
            checkValues(task2Snapshot(observer), before);
            checkValues(String.valueOf(conn.getAutoCommit()), "true");
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static ActPerformanceDetails[] novemberLineUp(LocalDateTime start, boolean invalid) {
        // The invalid example leaves 70 minutes between the second and third acts.
        return new ActPerformanceDetails[] {
            new ActPerformanceDetails(3, 20000, start, 30),
            new ActPerformanceDetails(4, 30000, start.plusMinutes(30), 40),
            new ActPerformanceDetails(6, 10000, start.plusMinutes(invalid ? 140 : 90), 20)
        };
    }

    private static String task2Counts(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("""
                SELECT CONCAT_WS(',', (SELECT COUNT(*) FROM act), (SELECT COUNT(*) FROM venue),
                    (SELECT COUNT(*) FROM gig), (SELECT COUNT(*) FROM act_gig),
                    (SELECT COUNT(*) FROM gig_ticket), (SELECT COUNT(*) FROM ticket))
                """)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static String task2Snapshot(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("""
                SELECT JSONB_BUILD_ARRAY(
                    (SELECT JSONB_AGG(a ORDER BY actid) FROM act a),
                    (SELECT JSONB_AGG(v ORDER BY venueid) FROM venue v),
                    (SELECT JSONB_AGG(g ORDER BY gigid) FROM gig g),
                    (SELECT JSONB_AGG(p ORDER BY gigid, ontime) FROM act_gig p),
                    (SELECT JSONB_AGG(f ORDER BY gigid, pricetype) FROM gig_ticket f),
                    (SELECT JSONB_AGG(t ORDER BY ticketid) FROM ticket t))
                """)) {
            rs.next();
            return rs.getString(1);
        }
    }

    public static boolean testTask3() {
        int gigID = 24;
        String name = "B Simpson";
        String email = "bsimpson@testemail";
        String purchase = """
            SELECT ticketid, pricetype, cost, customername, customeremail
            FROM ticket WHERE gigid = ?
            """;

        try (Connection conn = GigSystem.getSocketConnection();
             Connection observer = GigSystem.getSocketConnection();
             PreparedStatement stmt = observer.prepareStatement(purchase)) {
            stmt.setInt(1, gigID);
            try (ResultSet rs = stmt.executeQuery()) {
                checkValues(String.valueOf(rs.next()), "false");
            }

            String before = task3Snapshot(observer, null);
            GigSystem.task3(conn, gigID, name, email, "A");

            int ticketID;
            try (ResultSet rs = stmt.executeQuery()) {
                checkValues(String.valueOf(rs.next()), "true");
                ticketID = rs.getInt("ticketid");
                checkValues(rs.getString("pricetype"), "A");
                checkValues(rs.getString("cost"), "40");
                checkValues(rs.getString("customername"), name);
                checkValues(rs.getString("customeremail"), email);
                checkValues(String.valueOf(rs.next()), "false");
            }

            checkValues(task3Snapshot(observer, ticketID), before);
            checkValues(String.valueOf(conn.getAutoCommit()), "true");
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static String task3Snapshot(Connection conn, Integer newTicketID) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("""
                SELECT JSONB_BUILD_ARRAY(
                    (SELECT JSONB_AGG(a ORDER BY actid) FROM act a),
                    (SELECT JSONB_AGG(v ORDER BY venueid) FROM venue v),
                    (SELECT JSONB_AGG(g ORDER BY gigid) FROM gig g),
                    (SELECT JSONB_AGG(p ORDER BY gigid, ontime) FROM act_gig p),
                    (SELECT JSONB_AGG(f ORDER BY gigid, pricetype) FROM gig_ticket f),
                    (SELECT JSONB_AGG(t ORDER BY ticketid) FROM ticket t WHERE ticketid IS DISTINCT FROM ?))
                """)) {
            stmt.setObject(1, newTicketID, java.sql.Types.INTEGER);
            try (ResultSet rs = stmt.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    public static boolean testTask4() {
        int gigID = 40;
        String[][] customers = {{"c2 c2", "c22cc@example.com"}, {"d3 d3", "d33dd@example.com"}};
        String[][] lineUp = {{"Scalar Swift", "20:00", "21:15"}};

        try (Connection conn = GigSystem.getSocketConnection();
             Connection observer = GigSystem.getSocketConnection()) {
            checkValues(Arrays.deepToString(GigSystem.task1(observer, gigID)), Arrays.deepToString(lineUp));
            String before = task4Snapshot(observer, gigID);
            checkValues(Arrays.deepToString(GigSystem.task4(conn, gigID, "Scalar Swift")),
                        Arrays.deepToString(customers));
            checkValues(task4Snapshot(observer, gigID), before);

            try (PreparedStatement stmt = observer.prepareStatement("""
                    SELECT g.gigstatus, f.price, COUNT(t.ticketid),
                           COUNT(t.ticketid) FILTER (WHERE t.cost = 0)
                    FROM gig g JOIN gig_ticket f USING (gigid)
                    LEFT JOIN ticket t ON t.gigid = f.gigid AND t.pricetype = f.pricetype
                    WHERE g.gigid = ? AND f.pricetype = 'A'
                    GROUP BY g.gigstatus, f.price
                    """)) {
                stmt.setInt(1, gigID);
                try (ResultSet rs = stmt.executeQuery()) {
                    checkValues(Arrays.deepToString(GigSystem.convertResultToStrings(rs)), "[[C, 40, 2, 2]]");
                }
            }
            checkValues(String.valueOf(conn.getAutoCommit()), "true");
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static String task4Snapshot(Connection conn, int gigID) throws SQLException {
        // Compare all rows apart from the target gig's status and its purchased costs.
        try (PreparedStatement stmt = conn.prepareStatement("""
                SELECT JSONB_BUILD_ARRAY(
                    (SELECT JSONB_AGG(a ORDER BY actid) FROM act a),
                    (SELECT JSONB_AGG(v ORDER BY venueid) FROM venue v),
                    (SELECT JSONB_AGG(CASE WHEN gigid = ? THEN TO_JSONB(g) - 'gigstatus'
                                           ELSE TO_JSONB(g) END ORDER BY gigid) FROM gig g),
                    (SELECT JSONB_AGG(p ORDER BY gigid, ontime) FROM act_gig p),
                    (SELECT JSONB_AGG(f ORDER BY gigid, pricetype) FROM gig_ticket f),
                    (SELECT JSONB_AGG(CASE WHEN gigid = ? THEN TO_JSONB(t) - 'cost'
                                           ELSE TO_JSONB(t) END ORDER BY ticketid) FROM ticket t))
                """)) {
            stmt.setInt(1, gigID);
            stmt.setInt(2, gigID);
            try (ResultSet rs = stmt.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    public static boolean testTask5(){
        Connection conn = GigSystem.getSocketConnection();
        String[][] out = GigSystem.task5(conn);
        //This data should work for the main set of test data.
        int numTickets[] = {1600, 2000, 1525, 1225, 1650, 1525, 1300, 1850, 2023, 398, 1873, 1849, 1125, 1949, 1498, 1073, 1900, 399, 749, 1425, 697, 1098, 2875, 825, 1224, 1849, 1149, 1525, 1625, 1548, 850, 300, 524, 775, 1297, 2522, 1274, 1150, 2250, 1223, 1974, 950, 775, 525, 749, 1800, 1900, 973, 298, 2275};
        try{
            checkValues(String.valueOf(out.length), String.valueOf(numTickets.length));
            for (int i = 0; i < numTickets.length; i++) {
                checkValues(String.valueOf(out[i].length), "2");
                checkValues(out[i][0], String.valueOf(i + 1));
                checkValues(out[i][1], String.valueOf(numTickets[i]));
            }
        }catch(Exception e){
            e.printStackTrace();
            try{
                conn.close();
            }catch(Exception e2){
                e2.printStackTrace();
            }
            return false;
        }
        try{
            conn.close();
        }catch(Exception e){
            e.printStackTrace();
        }
        return true;
    }

    public static boolean testTask6(){
        Connection conn = GigSystem.getSocketConnection();
        String[][] out = GigSystem.task6(conn);
        String[] acts = {"QLS","QLS","QLS","ViewBee 40","ViewBee 40","ViewBee 40","Scalar Swift","Scalar Swift","Scalar Swift","Scalar Swift",
        "Join Division","Join Division","Join Division","Join Division","The Selecter","The Selecter","The Selecter","The Where","The Where","The Where",
        "The Where","The Where"};
        String[] years = {"2018","2019","Total","2017","2018","Total","2017","2018","2019","Total","2016","2018","2020","Total","2017","2018","Total","2016","2017","2018","2020","Total"};
        String[] totals = {"2","1","3","3","1","4","3","1","1","5","2","2","3","7","4","4","8","1","3","5","4","13"};
        try{
            if(out.length != acts.length){
                throw new TestFailedException("Length " + out.length,"Length " + acts.length);
            }
            if(out[0].length != 3){
                throw new TestFailedException("Columns " + out[0].length, "3");
            }
            for(int i = 0; i < acts.length; i++){
                checkValues(out[i][0], acts[i]);
                checkValues(out[i][1], years[i]);
                checkValues(out[i][2], totals[i]);
            }
        }catch(Exception e){
            e.printStackTrace();
            try{
                conn.close();
            }catch(Exception e2){
                e2.printStackTrace();
            }
            return false;
        }
        try{
            conn.close();
        }catch(Exception e){
            e.printStackTrace();
        }
        return true;
    }

    public static boolean testTask7(){
        //In the test data the solution is...
        Connection conn = GigSystem.getSocketConnection();
        String[][] out = GigSystem.task7(conn);
        String[] acts = {"Join Division","QLS","Scalar Swift","Scalar Swift"};
        String[] customers = {"G Jones","[None]","G Jones", "J Smith"};
        try {
            if(out.length != acts.length){
                throw new TestFailedException("Length " + out.length,"Length " + acts.length);
            }
            if(out[0].length != 2){
                throw new TestFailedException("Columns " + out[0].length, "2");
            }
            for(int i = 0; i < acts.length; i++){
                checkValues(out[i][0],acts[i]);
                checkValues(out[i][1],customers[i]);
            }
        } catch (Exception e) {
            e.printStackTrace();
            try{
                conn.close();
            }catch(Exception e2){
                e2.printStackTrace();
            }
            return false;
        }
        try{
            conn.close();
        }catch(Exception e){
            e.printStackTrace();
        }
        return true;
    }

    public static boolean testTask8(){
        //In the test data the solution is...
        Connection conn = GigSystem.getSocketConnection();
        String[][] out = GigSystem.task8(conn);
        String[] venues = {"Arts Centre Theatre","Big Hall","Big Hall","Cinema","City Hall","Symphony Hall","Symphony Hall","Symphony Hall",
        "Symphony Hall","Symphony Hall","Symphony Hall","Town Hall","Town Hall","Village Green","Village Hall"};
        String[] acts = {"Join Division","The Where","Join Division","Join Division","Join Division","ViewBee 40","Scalar Swift","QLS","The Selecter","The Where",
        "Join Division","The Where","Join Division","Join Division","Join Division"};
        String[] seats = {"150","675","375","175","225","1275","1250","1225","1200","825","525","575","275","100","75"};
        try {
            if(out.length != acts.length){
                throw new TestFailedException("Length " + out.length,"Length " + acts.length);
            }
            if(out[0].length != 3){
                throw new TestFailedException("Columns " + out[0].length, "3");
            }
            for(int i = 0; i < acts.length; i++){
                checkValues(out[i][0],venues[i]);
                checkValues(out[i][1],acts[i]);
                checkValues(out[i][2],seats[i]);
            }
            try{
                conn.close();
            }catch(Exception e){
                e.printStackTrace();
            }
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            try{
                conn.close();
            }catch(Exception e2){
                e2.printStackTrace();
            }
            return false;
        }
    }
    
    //Make your own if you like, these are based on local theatres
    static String[] venues = {"Big Hall","Arts Centre Theatre","City Hall","Village Green","Village Hall","Cinema","Symphony Hall","Town Hall"};

    /** 
    * This method generates an SQL file that you can use to populate the database
    * Note we are outputing statements rather than using JDBC
    * Do not confuse this method with the prepared statements you should be writing in the other file
    * In GigSystem.java, you must use JDBC methods rather than generating SQL files like this
    */
    private static void generateTestDataMain(int seednum) throws SQLException{
        Random rn = null;
        if(seednum == -1){
            rn = new Random();
        }else{
            rn = new Random(seednum);
        }        

        Act[] acts = generateActs(rn);

        int numGigs = 50;
        int[] ticketPrice = new int[numGigs];

        for(int i = 0; i < acts.length; i++){
            System.out.format("INSERT INTO ACT (actid, actname, genre, standardfee) VALUES(%d,'%s','Music',%d);\n",i+1,acts[i].actName,acts[i].standardFee);
        }
        
        for(int i = 0; i < venues.length; i++){
            //The venues intentionally have a very low capacity to make it easier to test capacity without having loads of tickets to worry about!
            System.out.format("INSERT INTO VENUE (venueid, venuename, hirecost, capacity) VALUES (%d,'%s',%d,%d);\n",i+1,venues[i],1000*(1+rn.nextInt(20)),1+rn.nextInt(20));
        }

        for(int i = 0; i < numGigs; i++){
            ticketPrice[i] = 10 * (rn.nextInt(10)+1);
            //Although for now we can assume each ticket costs £40
            ticketPrice[i] = 40;
            int year = 2016 + rn.nextInt(5);
            int month = 1 + rn.nextInt(11);
            //Note this isn't evenly distributed, only considering up to 28th of each month
            int day = 1 + rn.nextInt(28);
            int time = 18 + rn.nextInt(3);
            GregorianCalendar gc = new GregorianCalendar();
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm");
            gc.set(year,month,day,time,0);
            sdf.setCalendar(gc);
            Date gigStartDate = gc.getTime();
            System.out.format("INSERT INTO GIG (gigid, venueid, gigtitle, gigdatetime, gigstatus) VALUES (%d,%d,'%s','%s','G');\n",(i+1),(1+rn.nextInt(venues.length)),"Test title",sdf.format(gigStartDate));

            int totalDuration = 0;
            boolean enoughActs = false;
            while(totalDuration < 180 && !enoughActs){
                int actID = 1+rn.nextInt(acts.length);
                int duration = 20 + (10 * rn.nextInt(7));
                Date onDate = new Date(gigStartDate.getTime() + totalDuration * 60 * 1000);

                //If you want to test what happens when there is a gap of more than 15 minutes, modify the below line
                int gap = 5 * rn.nextInt(4);
                totalDuration = totalDuration + duration + gap;
                if(rn.nextInt(3) == 0){
                    enoughActs = true;
                }
                System.out.format("INSERT INTO ACT_GIG (actid, gigid, actgigfee, ontime, duration) VALUES(%d,%d,%d,'%s',%d);\n",actID,(i+1),acts[actID - 1].standardFee,sdf.format(onDate),duration);
            }

            System.out.format("INSERT INTO GIG_TICKET (gigid, pricetype, price) VALUES(%d,'A',%d);\n",(i+1),ticketPrice[i]);
        }

        int numCustomers = 10;

        //You can make more imaginitive customer names if you like
        Customer customers[] = new Customer[numCustomers];
        for(int i = 0; i < numCustomers; i++){
            String fname = Character.toString((char)(97+(i%26))) + i;
            String lname = Character.toString((char)(97+(i%26))) + i;
            String name = fname + " " + lname;
            String email = Integer.toString(i) + Character.toString((char)(97+(i%26))) + Character.toString((char)(97+(i%26)));
            customers[i] = new Customer(name,email);
        }
        
        for(int i = 0; i < 40; i++){
            int custID = rn.nextInt(10);
            int gigID = rn.nextInt(50) + 1;
            System.out.format("INSERT INTO TICKET (ticketid,gigid,CustomerName,CustomerEmail,pricetype,cost) VALUES (DEFAULT,%d,'%s','%s','A',%d);\n",gigID,customers[custID].name,customers[custID].email,ticketPrice[gigID-1]);
        }

    }

    public static Act[] generateActs(Random r){
        //Feel free to add/change act names
        String[] acts = {"QLS", "The Where", "Join Division", "The Selecter", "Scalar Swift", "ViewBee 40"};
        Act[] allActs = new Act[acts.length];
        for(int i = 0; i < acts.length; i++){
            allActs[i] = new Act(r,acts[i]);
        }
        return allActs;
    }

    private static void checkValues(String provided, String expected) throws TestFailedException{
        if(!provided.equals(expected)){
            throw new TestFailedException(provided, expected);
        }
    }
}

class Act{
    public int standardFee;
    public String actName;
    Act(Random r, String name){
        standardFee = 1000 * (1+ r.nextInt(40));
        actName = name;
    }
}

class Customer{
    public String name;
    public String email;
    Customer(String name, String email){
        this.name = name;
        this.email = email;
    }   
}

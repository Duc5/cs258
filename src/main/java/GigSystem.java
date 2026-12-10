import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Savepoint;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import java.time.LocalDateTime;
import java.sql.Timestamp;

public class GigSystem {

    public static void main(String[] args) {

        // You should only need to fetch the connection details once
        // You might need to change this to either getSocketConnection() or getPortConnection() - see below
        Connection conn = getSocketConnection();

        boolean repeatMenu = true;

        while(repeatMenu){
            System.out.println("_________________________");
            System.out.println("________GigSystem________");
            System.out.println("_________________________");

            
            System.out.println("q: Quit");

            String menuChoice = readEntry("Please choose an option: ");

            if(menuChoice.length() == 0){
                //Nothing was typed (user just pressed enter) so start the loop again
                continue;
            }
            char option = menuChoice.charAt(0);

            /**
             * If you are going to implement a menu, you must read input before you call the actual methods
             * Do not read input from any of the actual task methods
             */
            switch(option){
                case '1':
                    break;

                case '2':
                    break;
                case '3':
                    break;
                case '4':
                    break;
                case '5':
                    break;
                case '6':
                    break;
                case '7':
                    break;
                case '8':
                    break;
                case 'q':
                    repeatMenu = false;
                    break;
                default: 
                    System.out.println("Invalid option");
            }
        }
        try{
            conn.close();
        }catch(Exception e){
            e.printStackTrace();
        }

    }

    /*
     * You should not change the names, input parameters or return types of any of the predefined methods in GigSystem.java
     * You may add extra methods if you wish (and you may overload the existing methods - as long as the original version is implemented)
     */

    public static String[][] task1(Connection conn, int gigID) {
        String sql = """
            SELECT a.actname, TO_CHAR(p.ontime, 'HH24:MI') AS ontime,
                   TO_CHAR(p.offtime, 'HH24:MI') AS offtime
            FROM performance_times p
            JOIN act a ON a.actid = p.actid
            WHERE p.gigid = ?
            ORDER BY p.ontime
            """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, gigID);
            try (ResultSet rs = stmt.executeQuery()) {
                return convertResultToStrings(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static void task2(Connection conn, String venue, String gigTitle,
                             LocalDateTime gigStart, int adultTicketPrice, ActPerformanceDetails[] actDetails) {
        if (actDetails == null || actDetails.length == 0) {
            return;
        }

        // The assessment defines the start as the earliest performance in the input.
        LocalDateTime start = null;
        for (ActPerformanceDetails detail : actDetails) {
            if (detail == null || detail.getOnTime() == null) {
                return;
            }
            LocalDateTime onTime = detail.getOnTime();
            if (start == null || onTime.isBefore(start)) {
                start = onTime;
            }
        }

        String insertGig = """
            INSERT INTO gig (venueid, gigtitle, gigdatetime, gigstatus)
            SELECT venueid, ?, ?, 'G'
            FROM venue WHERE venuename = ?
            RETURNING gigid
            """;
        String insertPrice = """
            INSERT INTO gig_ticket (gigid, pricetype, price) VALUES (?, 'A', ?)
            """;
        String insertPerformance = """
            INSERT INTO act_gig (actid, gigid, actgigfee, ontime, duration)
            VALUES (?, ?, ?, ?, ?)
            """;

        try {
            // Use a savepoint if the caller already owns the transaction.
            boolean ownTransaction = conn.getAutoCommit();
            Savepoint beforeTask = null;
            if (ownTransaction) {
                conn.setAutoCommit(false);
            } else {
                beforeTask = conn.setSavepoint();
            }

            try {
                // Serialize cooperating writers before looking up the venue or inserting any rows.
                try (PreparedStatement stmt = conn.prepareStatement(
                        "LOCK TABLE gig IN SHARE ROW EXCLUSIVE MODE")) {
                    stmt.execute();
                }

                int gigID;
                try (PreparedStatement stmt = conn.prepareStatement(insertGig)) {
                    stmt.setString(1, gigTitle);
                    stmt.setObject(2, start);
                    stmt.setString(3, venue);
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("Unknown venue: " + venue);
                        }
                        gigID = rs.getInt(1);
                    }
                }

                try (PreparedStatement stmt = conn.prepareStatement(insertPrice)) {
                    stmt.setInt(1, gigID);
                    stmt.setInt(2, adultTicketPrice);
                    stmt.executeUpdate();
                }

                try (PreparedStatement stmt = conn.prepareStatement(insertPerformance)) {
                    for (ActPerformanceDetails detail : actDetails) {
                        stmt.setInt(1, detail.getActID());
                        stmt.setInt(2, gigID);
                        stmt.setInt(3, detail.getFee());
                        stmt.setObject(4, detail.getOnTime());
                        stmt.setInt(5, detail.getDuration());
                        stmt.addBatch();
                    }
                    stmt.executeBatch();
                }

                if (ownTransaction) {
                    // The deferred constraints validate the entire gig at commit.
                    conn.commit();
                } else {
                    // Check this gig without committing unrelated work or changing constraint modes.
                    String validate = """
                        SELECT validate_gig_schedule(gigid), validate_act_travel(gigid),
                               validate_venue_schedule(gigid), validate_gig_tickets(gigid)
                        FROM gig WHERE gigid = ?
                        """;
                    try (PreparedStatement stmt = conn.prepareStatement(validate)) {
                        stmt.setInt(1, gigID);
                        stmt.execute();
                    }
                    conn.releaseSavepoint(beforeTask);
                }
            } catch (SQLException | RuntimeException e) {
                e.printStackTrace();
                if (ownTransaction) {
                    conn.rollback();
                } else {
                    conn.rollback(beforeTask);
                    conn.releaseSavepoint(beforeTask);
                }
            }

            // Restoring auto-commit after a failed rollback could commit partial work.
            if (ownTransaction) {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    public static void task3(Connection conn, int gigid, String name, String email, String ticketType) {
        String sql = """
            INSERT INTO ticket (gigid, pricetype, cost, customername, customeremail)
            SELECT gt.gigid, gt.pricetype, gt.price, ?, ?
            FROM gig_ticket gt JOIN gig g USING (gigid)
            WHERE gt.gigid = ? AND gt.pricetype = ? AND g.gigstatus = 'G'
            """;

        try {
            // Use a savepoint if the caller already owns the transaction.
            boolean ownTransaction = conn.getAutoCommit();
            Savepoint beforeTask = null;
            if (ownTransaction) {
                conn.setAutoCommit(false);
            } else {
                beforeTask = conn.setSavepoint();
            }

            try {
                // Serialize cooperating writers before looking up the fare or inserting a ticket.
                try (PreparedStatement stmt = conn.prepareStatement(
                        "LOCK TABLE gig IN SHARE ROW EXCLUSIVE MODE")) {
                    stmt.execute();
                }

                try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                    stmt.setString(1, name);
                    stmt.setString(2, email);
                    stmt.setInt(3, gigid);
                    stmt.setString(4, ticketType);
                    if (stmt.executeUpdate() != 1) {
                        throw new SQLException("No matching active gig and ticket type");
                    }
                }

                if (ownTransaction) {
                    conn.commit();
                } else {
                    // Check the booking without committing unrelated work or changing constraint modes.
                    try (PreparedStatement stmt = conn.prepareStatement("SELECT validate_gig_tickets(?)")) {
                        stmt.setInt(1, gigid);
                        stmt.execute();
                    }
                    conn.releaseSavepoint(beforeTask);
                }
            } catch (SQLException | RuntimeException e) {
                e.printStackTrace();
                if (ownTransaction) {
                    conn.rollback();
                } else {
                    conn.rollback(beforeTask);
                    conn.releaseSavepoint(beforeTask);
                }
            }

            // Restoring auto-commit after a failed rollback could commit partial work.
            if (ownTransaction) {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    public static String[][] task4(Connection conn, int gigID, String actName) {
        String lookup = """
            SELECT g.gigstatus, a.actid, COALESCE(h.actid = a.actid, false) AS headliner
            FROM gig g
            LEFT JOIN act a ON a.actname = ? AND EXISTS (
                SELECT 1 FROM act_gig p WHERE p.gigid = g.gigid AND p.actid = a.actid
            )
            LEFT JOIN gig_headliners h ON h.gigid = g.gigid
            WHERE g.gigid = ?
            """;
        String reschedule = """
            WITH removed AS (
                DELETE FROM act_gig WHERE gigid = ? AND actid = ?
                RETURNING ontime, duration
            )
            UPDATE act_gig p
            SET ontime = p.ontime - (
                SELECT SUM(r.duration) FROM removed r WHERE r.ontime < p.ontime
            ) * INTERVAL '1 minute'
            WHERE p.gigid = ? AND p.actid <> ?
              AND EXISTS (SELECT 1 FROM removed r WHERE r.ontime < p.ontime)
            """;
        String validateSchedule = """
            SELECT validate_gig_schedule(gigid), validate_act_travel(gigid),
                   validate_venue_schedule(gigid)
            FROM gig WHERE gigid = ?
            """;
        String customers = """
            SELECT DISTINCT customername, customeremail
            FROM ticket WHERE gigid = ? ORDER BY customername, customeremail
            """;

        try {
            boolean ownTransaction = conn.getAutoCommit();
            Savepoint beforeTask = null;
            if (ownTransaction) {
                conn.setAutoCommit(false);
            } else {
                beforeTask = conn.setSavepoint();
            }

            String[][] result;
            try {
                // Hold the writer lock across both the reschedule and any fallback.
                try (PreparedStatement stmt = conn.prepareStatement(
                        "LOCK TABLE gig IN SHARE ROW EXCLUSIVE MODE")) {
                    stmt.execute();
                }

                boolean cancelGig;
                Integer actID;
                try (PreparedStatement stmt = conn.prepareStatement(lookup)) {
                    stmt.setString(1, actName);
                    stmt.setInt(2, gigID);
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("Unknown gig: " + gigID);
                        }
                        cancelGig = "C".equals(rs.getString("gigstatus")) || rs.getBoolean("headliner");
                        actID = rs.getObject("actid", Integer.class);
                    }
                }

                if (!cancelGig && actID != null) {
                    Savepoint attempt = conn.setSavepoint();
                    try {
                        // Shift surviving sets by the duration of earlier removed sets, preserving breaks.
                        try (PreparedStatement stmt = conn.prepareStatement(reschedule)) {
                            stmt.setInt(1, gigID);
                            stmt.setInt(2, actID);
                            stmt.setInt(3, gigID);
                            stmt.setInt(4, actID);
                            stmt.executeUpdate();
                        }
                        // Detect rule violations while the original line-up can still be restored.
                        try (PreparedStatement stmt = conn.prepareStatement(validateSchedule)) {
                            stmt.setInt(1, gigID);
                            stmt.execute();
                        }
                    } catch (SQLException e) {
                        if (!"23514".equals(e.getSQLState())) {
                            throw e;
                        }
                        conn.rollback(attempt);
                        cancelGig = true;
                    }
                    conn.releaseSavepoint(attempt);
                }

                if (cancelGig) {
                    try (PreparedStatement stmt = conn.prepareStatement(
                            "UPDATE gig SET gigstatus = 'C' WHERE gigid = ?")) {
                        stmt.setInt(1, gigID);
                        stmt.executeUpdate();
                    }
                    try (PreparedStatement stmt = conn.prepareStatement(
                            "UPDATE ticket SET cost = 0 WHERE gigid = ?")) {
                        stmt.setInt(1, gigID);
                        stmt.executeUpdate();
                    }
                    if (!ownTransaction) {
                        try (PreparedStatement stmt = conn.prepareStatement("SELECT validate_gig_tickets(?)")) {
                            stmt.setInt(1, gigID);
                            stmt.execute();
                        }
                    }
                    try (PreparedStatement stmt = conn.prepareStatement(customers)) {
                        stmt.setInt(1, gigID);
                        try (ResultSet rs = stmt.executeQuery()) {
                            result = convertResultToStrings(rs);
                        }
                    }
                } else {
                    result = task1(conn, gigID);
                }
                if (result == null) {
                    throw new SQLException("Unable to retrieve Task 4 result");
                }

                if (ownTransaction) {
                    conn.commit();
                } else {
                    conn.releaseSavepoint(beforeTask);
                }
            } catch (SQLException | RuntimeException e) {
                e.printStackTrace();
                if (ownTransaction) {
                    conn.rollback();
                } else {
                    conn.rollback(beforeTask);
                    conn.releaseSavepoint(beforeTask);
                }
                result = null;
            }

            if (ownTransaction) {
                conn.setAutoCommit(true);
            }
            return result;
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static String[][] task5(Connection conn) {
        String sql = """
            WITH agreed_fees AS (
                SELECT DISTINCT gigid, actid, actgigfee FROM act_gig
            ), fees AS (
                SELECT gigid, SUM(actgigfee) AS total_fee
                FROM agreed_fees GROUP BY gigid
            ), revenue AS (
                SELECT gigid, SUM(cost) AS total_revenue
                FROM ticket GROUP BY gigid
            ), cheapest AS (
                SELECT gigid, MIN(price) AS min_price
                FROM gig_ticket WHERE price > 0 GROUP BY gigid
            )
            SELECT g.gigid, GREATEST(0, CEIL((v.hirecost + COALESCE(f.total_fee, 0)
                   - COALESCE(r.total_revenue, 0))::numeric / c.min_price)) AS tickets_required
            FROM gig g
            JOIN venue v USING (venueid)
            LEFT JOIN fees f USING (gigid)
            LEFT JOIN revenue r USING (gigid)
            JOIN cheapest c USING (gigid)
            WHERE g.gigstatus = 'G'
            ORDER BY g.gigid
            """;
        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            return convertResultToStrings(rs);
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static String[][] task6(Connection conn) {
        String sql = """
            WITH yearly AS (
                SELECT a.actname, EXTRACT(YEAR FROM g.gigdatetime)::integer AS sales_year,
                       COUNT(*) AS tickets_sold
                FROM gig_headliners h
                JOIN act a USING (actid)
                JOIN gig g USING (gigid)
                JOIN ticket t USING (gigid)
                WHERE g.gigstatus = 'G'
                GROUP BY a.actname, EXTRACT(YEAR FROM g.gigdatetime)::integer
            ), totals AS (
                SELECT actname, SUM(tickets_sold) AS tickets_sold
                FROM yearly GROUP BY actname
            ), report AS (
                SELECT actname, sales_year, tickets_sold FROM yearly
                UNION ALL
                SELECT actname, NULL::integer, tickets_sold FROM totals
            )
            SELECT r.actname, COALESCE(r.sales_year::text, 'Total') AS year,
                   r.tickets_sold
            FROM report r JOIN totals t USING (actname)
            ORDER BY t.tickets_sold, r.actname, r.sales_year NULLS LAST
            """;
        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            return convertResultToStrings(rs);
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static String[][] task7(Connection conn) {
        String sql = """
            WITH headline_gigs AS (
                SELECT h.actid, g.gigid, EXTRACT(YEAR FROM g.gigdatetime)::integer AS gig_year
                FROM gig_headliners h JOIN gig g USING (gigid)
                WHERE g.gigstatus = 'G'
            ), required_years AS (
                SELECT actid, COUNT(DISTINCT gig_year) AS year_count
                FROM headline_gigs GROUP BY actid
            ), attendance AS (
                SELECT h.actid, t.customeremail, t.customername,
                       COUNT(DISTINCT h.gig_year) AS years_attended,
                       COUNT(*) AS tickets_bought
                FROM headline_gigs h JOIN ticket t USING (gigid)
                GROUP BY h.actid, t.customeremail, t.customername
            ), regulars AS (
                SELECT p.actid, p.customeremail, p.customername, p.tickets_bought
                FROM attendance p JOIN required_years r USING (actid)
                WHERE p.years_attended = r.year_count
            )
            SELECT a.actname, COALESCE(c.customername, '[None]') AS customername
            FROM required_years r JOIN act a USING (actid)
            LEFT JOIN regulars c USING (actid)
            ORDER BY a.actname, c.tickets_bought DESC NULLS LAST,
                     c.customername, c.customeremail
            """;
        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            return convertResultToStrings(rs);
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static String[][] task8(Connection conn) {
        String sql = """
            WITH average_price AS (
                SELECT ROUND(AVG(t.cost)) AS price
                FROM ticket t JOIN gig g USING (gigid)
                WHERE g.gigstatus = 'G'
            ), pairings AS (
                SELECT v.venuename, a.actname, v.capacity,
                       CEIL((v.hirecost::numeric + a.standardfee) / p.price) AS tickets_required
                FROM venue v CROSS JOIN act a CROSS JOIN average_price p
            )
            SELECT venuename, actname, tickets_required
            FROM pairings WHERE tickets_required <= capacity
            ORDER BY venuename, tickets_required DESC, actname
            """;
        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            return convertResultToStrings(rs);
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    /**
     * Prompts the user for input
     * @param prompt Prompt for user input
     * @return the text the user typed
     */
    private static String readEntry(String prompt) {
        
        try {
            StringBuffer buffer = new StringBuffer();
            System.out.print(prompt);
            System.out.flush();
            int c = System.in.read();
            while(c != '\n' && c != -1) {
                buffer.append((char)c);
                c = System.in.read();
            }
            return buffer.toString().trim();
        } catch (IOException e) {
            return "";
        }

    }
     
    /**
    * Gets the connection to the database using the Postgres driver, connecting via unix sockets
    * @return A JDBC Connection object
    */
    public static Connection getSocketConnection() {
        Properties props = new Properties();
        props.setProperty("socketFactory", "org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg");
        props.setProperty("socketFactoryArg", System.getenv("HOME") + "/cs258-postgres/postgres/tmp/.s.PGSQL.5432");
        Connection conn;
        try {
            conn = DriverManager.getConnection("jdbc:postgresql://localhost/cwk", props);
            return conn;
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    /**
     * Gets the connection to the database using the Postgres driver, connecting via TCP/IP port
     * @return A JDBC Connection object
     */
    public static Connection getPortConnection() {
        
        String user = "postgres";
        String passwrd = "password";
        Connection conn;

        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException x) {
            System.out.println("Driver could not be loaded");
        }

        try {
            conn = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:5432/cwk?user="+ user +"&password=" + passwrd);
            return conn;
        } catch(SQLException e) {
            System.err.format("SQL State: %s\n%s\n", e.getSQLState(), e.getMessage());
            e.printStackTrace();
            System.out.println("Error retrieving connection");
            return null;
        }
    }

    /**
     * Iterates through a ResultSet and converts to a 2D Array of Strings
     * @param rs JDBC ResultSet
     * @return 2D Array of Strings
     */
     public static String[][] convertResultToStrings(ResultSet rs) {
        List<String[]> output = new ArrayList<>();
        String[][] out = null;
        try {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                String[] thisRow = new String[columns];
                for (int i = 0; i < columns; i++) {
                    thisRow[i] = rs.getString(i + 1);
                }
                output.add(thisRow);
            }
            out = new String[output.size()][columns];
            for (int i = 0; i < output.size(); i++) {
                out[i] = output.get(i);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return out;
    }

    public static void printTable(String[][] out){
        int numCols = out[0].length;
        int w = 20;
        int widths[] = new int[numCols];
        for(int i = 0; i < numCols; i++){
            widths[i] = w;
        }
        printTable(out,widths);
    }

    public static void printTable(String[][] out, int[] widths){
        for(int i = 0; i < out.length; i++){
            for(int j = 0; j < out[i].length; j++){
                System.out.format("%"+widths[j]+"s",out[i][j]);
                if(j < out[i].length - 1){
                    System.out.print(",");
                }
            }
            System.out.println();
        }
    }

}

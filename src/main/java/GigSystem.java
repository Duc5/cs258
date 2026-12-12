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

    // Task 1: Return the acts and performance times for a given gig.
    public static String[][] task1(Connection conn, int gigID) {
        // Use the performance view for finish times and sort by the original
        // timestamps to maintain chronological order across midnight.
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

    // Task 2: Create a gig, its adult ticket price and all performances
    // within a single transaction.
    public static void task2(Connection conn, String venue, String gigTitle,
                             LocalDateTime gigStart, int adultTicketPrice, ActPerformanceDetails[] actDetails) {
        // A gig cannot be created without any performances.
        if (actDetails == null || actDetails.length == 0) {
            return;
        }

        // Find the earliest performance regardless of the input array's order.
        // This determines the advertised gig start time.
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
        // Use an effectively final value for the transaction lambda.
        LocalDateTime earliestStart = start;

        // Find the venue by name and return the newly generated gig ID.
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

        // Create all related records together so a failure cannot leave a partial gig.
        writeTransaction(conn, ownTransaction -> {
            // Insert the gig and retrieve its generated ID for the dependent records.
            int gigID;
            try (PreparedStatement stmt = conn.prepareStatement(insertGig)) {
                stmt.setString(1, gigTitle);
                stmt.setObject(2, earliestStart);
                stmt.setString(3, venue);
                try (ResultSet rs = stmt.executeQuery()) {
                    // No returned row means the supplied venue does not exist.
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

            // Batch the performance inserts to reuse one prepared statement.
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

            if (!ownTransaction) {
                // If a transaction is already active, validate this gig directly
                // without committing unrelated changes.
                String validate = """
                    SELECT validate_gig_schedule(gigid), validate_gig_tickets(gigid)
                    FROM gig WHERE gigid = ?
                    """;
                executeForGig(conn, validate, gigID);
            }
            return null;
        });
    }

    // Task 3: Book a ticket at its advertised price for an active gig.
    public static void task3(Connection conn, int gigid, String name, String email, String ticketType) {
        // Insert the purchase directly from the advertised ticket price,
        // excluding cancelled gigs and unavailable ticket types.
        String sql = """
            INSERT INTO ticket (gigid, pricetype, cost, customername, customeremail)
            SELECT gt.gigid, gt.pricetype, gt.price, ?, ?
            FROM gig_ticket gt JOIN gig g USING (gigid)
            WHERE gt.gigid = ? AND gt.pricetype = ? AND g.gigstatus = 'G'
            """;

        writeTransaction(conn, ownTransaction -> {
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, name);
                stmt.setString(2, email);
                stmt.setInt(3, gigid);
                stmt.setString(4, ticketType);
                // A valid booking must insert exactly one ticket.
                if (stmt.executeUpdate() != 1) {
                    throw new SQLException("No matching active gig and ticket type");
                }
            }

            if (!ownTransaction) {
                // Check capacity and ticket costs without committing an existing transaction.
                executeForGig(conn, "SELECT validate_gig_tickets(?)", gigid);
            }
            return null;
        });
    }

    // Task 4: Remove an act and reschedule the remaining performances.
    // Cancel the entire gig if the act is the headliner or rescheduling is invalid.
    public static String[][] task4(Connection conn, int gigID, String actName) {
        // Find the gig, the departing act and whether it is the headliner.
        // Left joins retain the gig even if the specified act is not performing.
        String lookup = """
            SELECT g.gigstatus, a.actid, COALESCE(h.actid = a.actid, false) AS headliner
            FROM gig g
            LEFT JOIN act a ON a.actname = ? AND EXISTS (
                SELECT 1 FROM act_gig p WHERE p.gigid = g.gigid AND p.actid = a.actid
            )
            LEFT JOIN gig_headliners h ON h.gigid = g.gigid
            WHERE g.gigid = ?
            """;
        // Remove all sets by the departing act and retain their original times.
        // Shift each surviving set by the total duration of earlier removed sets,
        // keeping the original break durations in the adjusted schedule.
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
        String validateSchedule = "SELECT validate_gig_schedule(?)";
        // Return each affected customer once, even if they purchased multiple tickets.
        String customers = """
            SELECT DISTINCT customername, customeremail
            FROM ticket WHERE gigid = ? ORDER BY customername, customeremail
            """;

        return writeTransaction(conn, ownTransaction -> {
            boolean cancelGig;
            // Nullable because the specified act may not be part of this gig.
            Integer actID;
            try (PreparedStatement stmt = conn.prepareStatement(lookup)) {
                stmt.setString(1, actName);
                stmt.setInt(2, gigID);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (!rs.next()) {
                        throw new SQLException("Unknown gig: " + gigID);
                    }
                    // Skip rescheduling for cancelled gigs and departing headliners.
                    cancelGig = "C".equals(rs.getString("gigstatus")) || rs.getBoolean("headliner");
                    actID = rs.getObject("actid", Integer.class);
                }
            }

            if (!cancelGig && actID != null) {
                // Keep a savepoint so an unsuccessful rescheduling attempt can be undone.
                Savepoint attempt = conn.setSavepoint();
                try {
                    // Attempt to remove the act and adjust the remaining performances.
                    try (PreparedStatement stmt = conn.prepareStatement(reschedule)) {
                        stmt.setInt(1, gigID);
                        stmt.setInt(2, actID);
                        stmt.setInt(3, gigID);
                        stmt.setInt(4, actID);
                        stmt.executeUpdate();
                    }
                    // Detect rule violations while the original line-up can still be restored.
                    executeForGig(conn, validateSchedule, gigID);
                } catch (SQLException e) {
                    // Only business rule/check constraint violations lead to full cancellation.
                    // Other database errors must abort the task.
                    if (!"23514".equals(e.getSQLState())) {
                        throw e;
                    }
                    // Restore the original line-up before cancelling the entire gig.
                    conn.rollback(attempt);
                    cancelGig = true;
                }
                conn.releaseSavepoint(attempt);
            }

            String[][] result;
            if (cancelGig) {
                // Cancel the gig and refund purchases without changing the original
                // performances or advertised ticket prices.
                executeForGig(conn, "UPDATE gig SET gigstatus = 'C' WHERE gigid = ?", gigID);
                executeForGig(conn, "UPDATE ticket SET cost = 0 WHERE gigid = ?", gigID);
                if (!ownTransaction) {
                    executeForGig(conn, "SELECT validate_gig_tickets(?)", gigID);
                }
                // Full cancellation returns the customers affected by the cancellation.
                try (PreparedStatement stmt = conn.prepareStatement(customers)) {
                    stmt.setInt(1, gigID);
                    try (ResultSet rs = stmt.executeQuery()) {
                        result = convertResultToStrings(rs);
                    }
                }
            } else {
                // Reuse Task 1 to return the remaining line-up.
                result = task1(conn, gigID);
            }
            // Roll back the task if retrieving the required result fails.
            if (result == null) {
                throw new SQLException("Unable to retrieve Task 4 result");
            }
            return result;
        });
    }

    // Task 5: Calculate the additional tickets needed for each active gig to break even.
    public static String[][] task5(Connection conn) {
        String sql = """
            -- Count each act's agreed fee once per gig, regardless of repeated sets.
            WITH agreed_fees AS (
                SELECT DISTINCT gigid, actid, actgigfee FROM act_gig
            ), fees AS (
                -- Aggregate fees separately from revenue to avoid double counting.
                SELECT gigid, SUM(actgigfee) AS total_fee
                FROM agreed_fees GROUP BY gigid
            ), revenue AS (
                SELECT gigid, SUM(cost) AS total_revenue
                FROM ticket GROUP BY gigid
            ), cheapest AS (
                -- Exclude free tickets because they cannot recover outstanding costs.
                SELECT gigid, MIN(price) AS min_price
                FROM gig_ticket WHERE price > 0 GROUP BY gigid
            )
            -- Round up to whole tickets and return zero if costs are already covered.
            SELECT g.gigid, GREATEST(0, CEIL((v.hirecost + COALESCE(f.total_fee, 0)
                   - COALESCE(r.total_revenue, 0))::numeric / c.min_price)) AS tickets_required
            FROM gig g
            JOIN venue v USING (venueid)
            -- Retain gigs with no matching fee or revenue aggregate.
            LEFT JOIN fees f USING (gigid)
            LEFT JOIN revenue r USING (gigid)
            JOIN cheapest c USING (gigid)
            WHERE g.gigstatus = 'G'
            ORDER BY g.gigid
            """;
        return readReport(conn, sql);
    }

    // Task 6: Report yearly and overall ticket sales for each headlining act.
    public static String[][] task6(Connection conn) {
        String sql = """
            -- Count tickets sold at active headline gigs, grouped by act and year.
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
                -- Sum the yearly counts to obtain each act's overall ticket sales.
                SELECT actname, SUM(tickets_sold) AS tickets_sold
                FROM yearly GROUP BY actname
            ), report AS (
                -- Append total rows using a NULL year so they can be displayed last.
                SELECT actname, sales_year, tickets_sold FROM yearly
                UNION ALL
                SELECT actname, NULL::integer, tickets_sold FROM totals
            )
            -- Join overall totals again to order acts by total sales.
            -- NULLS LAST places each total after its yearly rows.
            SELECT r.actname, COALESCE(r.sales_year::text, 'Total') AS year,
                   r.tickets_sold
            FROM report r JOIN totals t USING (actname)
            ORDER BY t.tickets_sold, r.actname, r.sales_year NULLS LAST
            """;
        return readReport(conn, sql);
    }

    // Task 7: Find customers who purchased tickets in every year
    // that an act headlined an active gig.
    public static String[][] task7(Connection conn) {
        String sql = """
            -- Identify active headline gigs and their calendar years.
            WITH headline_gigs AS (
                SELECT h.actid, g.gigid, EXTRACT(YEAR FROM g.gigdatetime)::integer AS gig_year
                FROM gig_headliners h JOIN gig g USING (gigid)
                WHERE g.gigstatus = 'G'
            ), required_years AS (
                -- Count every headline year, including years with no ticket sales.
                SELECT actid, COUNT(DISTINCT gig_year) AS year_count
                FROM headline_gigs GROUP BY actid
            ), attendance AS (
                -- Count distinct years for qualification and total purchases for ordering.
                -- Email distinguishes customers who share the same name.
                SELECT h.actid, t.customeremail, t.customername,
                       COUNT(DISTINCT h.gig_year) AS years_attended,
                       COUNT(*) AS tickets_bought
                FROM headline_gigs h JOIN ticket t USING (gigid)
                GROUP BY h.actid, t.customeremail, t.customername
            ), regulars AS (
                -- Relational division: equal distinct-year counts mean the customer
                -- attended at least one headline gig in every required year.
                SELECT p.actid, p.customeremail, p.customername, p.tickets_bought
                FROM attendance p JOIN required_years r USING (actid)
                WHERE p.years_attended = r.year_count
            )
            -- Retain headliners with no regular customers and display them as [None].
            SELECT a.actname, COALESCE(c.customername, '[None]') AS customername
            FROM required_years r JOIN act a USING (actid)
            LEFT JOIN regulars c USING (actid)
            ORDER BY a.actname, c.tickets_bought DESC NULLS LAST,
                     c.customername, c.customeremail
            """;
        return readReport(conn, sql);
    }

    // Task 8: Find act and venue combinations that could cover their costs
    // using the rounded average historical ticket price.
    public static String[][] task8(Connection conn) {
        String sql = """
            -- Calculate and round the average purchased ticket cost at active gigs,
            -- including free tickets.
            WITH average_price AS (
                SELECT ROUND(AVG(t.cost)) AS price
                FROM ticket t JOIN gig g USING (gigid)
                WHERE g.gigstatus = 'G'
            ), pairings AS (
                -- Consider every act and venue pairing and round the required sales
                -- up to a whole number of tickets.
                SELECT v.venuename, a.actname, v.capacity,
                       CEIL((v.hirecost::numeric + a.standardfee) / p.price) AS tickets_required
                FROM venue v CROSS JOIN act a CROSS JOIN average_price p
            )
            -- Keep only pairings that can break even within the venue's capacity.
            SELECT venuename, actname, tickets_required
            FROM pairings WHERE tickets_required <= capacity
            ORDER BY venuename, tickets_required DESC, actname
            """;
        return readReport(conn, sql);
    }

    // Represents a database operation that can run inside the shared
    // transaction helper, with a task-specific return type.
    @FunctionalInterface
    private interface WriteOperation<T> {
        T run(boolean ownTransaction) throws SQLException;
    }

    // Runs a modifying task within a transaction so all its changes succeed
    // together, while preserving any transaction that is already active.
    private static <T> T writeTransaction(Connection conn, WriteOperation<T> operation) {
        try {
            // Start a transaction if auto-commit is enabled. Otherwise, create a
            // savepoint to protect changes made before this task.
            boolean ownTransaction = conn.getAutoCommit();
            Savepoint beforeTask = null;
            if (ownTransaction) conn.setAutoCommit(false);
            else beforeTask = conn.setSavepoint();

            T result;
            try {
                // Acquire a common lock before modifying tasks read or write data,
                // preventing concurrent task calls from interfering with one another.
                try (PreparedStatement stmt = conn.prepareStatement(
                        "LOCK TABLE gig IN SHARE ROW EXCLUSIVE MODE")) {
                    stmt.execute();
                }
                // Execute the task, committing only if this helper started the transaction.
                result = operation.run(ownTransaction);
                if (ownTransaction) conn.commit();
                else conn.releaseSavepoint(beforeTask);
            } catch (SQLException | RuntimeException e) {
                e.printStackTrace();
                // Undo only this task's changes if the transaction was already active.
                if (ownTransaction) conn.rollback();
                else {
                    conn.rollback(beforeTask);
                    conn.releaseSavepoint(beforeTask);
                }
                result = null;
            }
            // Restore auto-commit only after a successful commit or rollback,
            // as enabling it can commit pending changes.
            if (ownTransaction) conn.setAutoCommit(true);
            return result;
        } catch (SQLException e) {
            e.printStackTrace();
            return null;
        }
    }

    // Execute a statement that takes one gig ID and requires no returned data.
    // Propagate SQL errors so the surrounding transaction can handle failures.
    private static void executeForGig(Connection conn, String sql, int gigID)
            throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, gigID);
            stmt.execute();
        }
    }

    // Execute a report query and convert its result into the required 2D array.
    // Shared by Tasks 5 to 8 to avoid repeated JDBC code.
    private static String[][] readReport(Connection conn, String sql) {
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

    // Print a result table using the default column width.
    public static void printTable(String[][] out){
        int numCols = out[0].length;
        int w = 20;
        int widths[] = new int[numCols];
        for(int i = 0; i < numCols; i++){
            widths[i] = w;
        }
        printTable(out,widths);
    }

    // Print a result table using the supplied column widths.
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

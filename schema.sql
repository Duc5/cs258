-- Stores each act's details and standard performance fee.
-- Unique names allow acts to be identified by name in task queries.
CREATE TABLE act (
    actid SERIAL PRIMARY KEY,
    actname VARCHAR(100) NOT NULL UNIQUE,
    genre VARCHAR(10) NOT NULL,
    standardfee INTEGER NOT NULL CHECK (standardfee >= 0)
);

-- Stores venue details, hire costs and maximum ticket capacities.
-- Venue names are unique for lookups when organising gigs.
CREATE TABLE venue (
    venueid SERIAL PRIMARY KEY,
    venuename VARCHAR(100) NOT NULL UNIQUE,
    hirecost INTEGER NOT NULL CHECK (hirecost >= 0),
    capacity INTEGER NOT NULL CHECK (capacity >= 0)
);

-- Stores scheduled gigs and links each gig to its venue.
-- Status G means going ahead and C means cancelled.
CREATE TABLE gig (
    gigid SERIAL PRIMARY KEY,
    venueid INTEGER NOT NULL REFERENCES venue(venueid),
    gigtitle VARCHAR(100) NOT NULL,
    gigdatetime TIMESTAMP NOT NULL,
    gigstatus VARCHAR(1) NOT NULL CHECK (gigstatus IN ('G', 'C')),
    -- BR-10: Gigs must start between 09:00 and 23:59.
    CONSTRAINT valid_gig_start CHECK (
        gigdatetime::TIME BETWEEN TIME '09:00' AND TIME '23:59'
    )
);

-- Stores individual performances and their agreed act fees.
-- An act may perform multiple sets within the same gig.
CREATE TABLE act_gig (
    actid INTEGER NOT NULL REFERENCES act(actid),
    gigid INTEGER NOT NULL REFERENCES gig(gigid),
    actgigfee INTEGER NOT NULL CHECK (actgigfee >= 0),
    ontime TIMESTAMP NOT NULL,
    -- BR-5: Each performance must last between 15 and 90 minutes.
    duration INTEGER NOT NULL CHECK (duration BETWEEN 15 AND 90),
    -- Identify each performance by its gig and start time.
    -- Deferrable uniqueness allows multiple start times to shift in one update.
    CONSTRAINT act_gig_pkey PRIMARY KEY (gigid, ontime)
        DEFERRABLE INITIALLY IMMEDIATE
);

-- Stores the ticket types offered at each gig and their advertised prices.
CREATE TABLE gig_ticket (
    gigid INTEGER NOT NULL REFERENCES gig(gigid),
    pricetype VARCHAR(2) NOT NULL,
    price INTEGER NOT NULL CHECK (price >= 0),
    PRIMARY KEY (gigid, pricetype),
    -- Adult tickets must have a positive price; other types may be free.
    CONSTRAINT positive_adult_price CHECK (pricetype <> 'A' OR price > 0)
);

-- Records individual ticket purchases and customer details.
-- Purchased costs are stored separately so refunds do not alter advertised prices.
CREATE TABLE ticket (
    ticketid SERIAL PRIMARY KEY,
    gigid INTEGER NOT NULL,
    pricetype VARCHAR(2) NOT NULL,
    cost INTEGER NOT NULL CHECK (cost >= 0),
    customername VARCHAR(100) NOT NULL,
    customeremail VARCHAR(100) NOT NULL,
    -- A purchase must match a price type offered for this particular gig.
    FOREIGN KEY (gigid, pricetype) REFERENCES gig_ticket(gigid, pricetype)
);

-- Calculates each performance's end timestamp for line-ups and schedule checks.
CREATE VIEW performance_times AS
SELECT actid, gigid, actgigfee, ontime, duration,
       ontime + duration * INTERVAL '1 minute' AS offtime
FROM act_gig;

-- Finds each gig's finishing time for duration, curfew and venue turnaround checks.
CREATE VIEW gig_end_times AS
SELECT gigid, MAX(offtime) AS endtime
FROM performance_times
GROUP BY gigid;

-- Identifies each gig's headliner by joining its latest start time
-- back to the corresponding performance.
CREATE VIEW gig_headliners AS
SELECT performance.gigid, performance.actid
FROM act_gig AS performance
JOIN (
    SELECT gigid, MAX(ontime) AS last_ontime
    FROM act_gig
    GROUP BY gigid
) AS last_performance
    ON performance.gigid = last_performance.gigid
    AND performance.ontime = last_performance.last_ontime;

-- Validates a gig's schedule against the scheduling business rules.
-- Raises a check constraint violation if any rule is broken.
-- SQLSTATE 23514 allows Task 4 to recognise business rule violations.
CREATE FUNCTION validate_gig_schedule(p_gigid INTEGER)
RETURNS VOID
LANGUAGE plpgsql
AS $$
DECLARE
    gig_start TIMESTAMP;
    gig_end TIMESTAMP;
    first_performance TIMESTAMP;
    curfew TIMESTAMP;
BEGIN
    -- Retrieve the gig's start and end times, including gigs without performances.
    SELECT scheduled_gig.gigdatetime, ending.endtime
    INTO gig_start, gig_end
    FROM gig AS scheduled_gig
    LEFT JOIN gig_end_times AS ending USING (gigid)
    WHERE scheduled_gig.gigid = p_gigid;

    -- A deleted gig no longer needs to be validated.
    IF NOT FOUND THEN
        RETURN;
    END IF;

    -- BR-7: The first performance must start at the advertised gig time.
    -- IS DISTINCT FROM also rejects gigs with no performances.
    SELECT MIN(ontime)
    INTO first_performance
    FROM act_gig
    WHERE gigid = p_gigid;

    IF first_performance IS DISTINCT FROM gig_start THEN
        RAISE EXCEPTION 'BR-7: First performance must start at the advertised time for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-1/2/5: Compare each performance with the previous one using LAG.
    -- Reject overlaps, invalid intervals and uninterrupted sets by the same act.
    -- Any overlap must also cause an overlap between adjacent performances.
    IF EXISTS (
        SELECT 1
        FROM (
            SELECT actid, ontime,
                   LAG(actid) OVER (ORDER BY ontime) AS previous_act,
                   LAG(offtime) OVER (ORDER BY ontime) AS previous_end
            FROM performance_times
            WHERE gigid = p_gigid
        ) AS schedule
        WHERE ontime < previous_end
           OR (ontime > previous_end AND ontime - previous_end NOT BETWEEN
               INTERVAL '15 minutes' AND INTERVAL '30 minutes')
           OR (ontime = previous_end AND actid = previous_act)
    ) THEN
        RAISE EXCEPTION 'BR-1/2/5: Invalid transition between performances for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-4: All sets by an act at the same gig must use the same agreed fee.
    -- Different minimum and maximum fees indicate inconsistent payments.
    IF EXISTS (
        SELECT 1
        FROM act_gig
        WHERE gigid = p_gigid
        GROUP BY actid
        HAVING MIN(actgigfee) <> MAX(actgigfee)
    ) THEN
        RAISE EXCEPTION 'BR-4: Inconsistent act fees for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-9: The gig must last at least 60 minutes, including intervals.
    IF gig_end < gig_start + INTERVAL '60 minutes' THEN
        RAISE EXCEPTION 'BR-9: Gig % is shorter than 60 minutes',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-10: Any Rock or Pop act brings the gig's curfew forward to 23:00.
    -- Otherwise the curfew is 01:00 the following day.
    IF EXISTS (
        SELECT 1
        FROM act_gig AS performance
        JOIN act AS performer USING (actid)
        WHERE performance.gigid = p_gigid AND performer.genre IN ('Rock', 'Pop')
    ) THEN
        curfew := DATE_TRUNC('day', gig_start) + INTERVAL '23 hours';
    ELSE
        curfew := DATE_TRUNC('day', gig_start) + INTERVAL '25 hours';
    END IF;

    -- Compare full timestamps to handle gigs that finish after midnight.
    IF gig_end > curfew THEN
        RAISE EXCEPTION 'BR-10: Gig % exceeds its curfew',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-3: Compare performances by the same act at different active venues.
    -- The two time comparisons detect insufficient travel time in either order.
    IF EXISTS (
        SELECT 1
        FROM performance_times p1
        JOIN performance_times p2
            ON p1.actid = p2.actid
            AND p1.gigid <> p2.gigid
        JOIN gig g1 ON p1.gigid = g1.gigid
        JOIN gig g2 ON p2.gigid = g2.gigid
        WHERE p1.gigid = p_gigid
          AND g1.gigstatus = 'G'
          AND g2.gigstatus = 'G'
          AND g1.venueid <> g2.venueid
          -- Allow at least 60 minutes between one performance ending and the next starting.
          AND p1.ontime < p2.offtime + INTERVAL '60 minutes'
          AND p2.ontime < p1.offtime + INTERVAL '60 minutes'
    ) THEN
        RAISE EXCEPTION 'BR-3: Insufficient act travel time for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-6: Check that active gigs at the same venue are at least
    -- three hours apart, regardless of which gig occurs first.
    IF EXISTS (
        SELECT 1
        FROM gig g1
        JOIN gig g2
            ON g1.venueid = g2.venueid
            AND g1.gigid <> g2.gigid
        JOIN gig_end_times e1 ON g1.gigid = e1.gigid
        JOIN gig_end_times e2 ON g2.gigid = e2.gigid
        WHERE g1.gigid = p_gigid
          AND g1.gigstatus = 'G'
          AND g2.gigstatus = 'G'
          AND g1.gigdatetime < e2.endtime + INTERVAL '180 minutes'
          AND g2.gigdatetime < e1.endtime + INTERVAL '180 minutes'
    ) THEN
        RAISE EXCEPTION 'BR-6: Insufficient venue turnaround time for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;
END;
$$;

-- Validates ticket availability, venue capacity and purchased ticket costs.
CREATE FUNCTION validate_gig_tickets(p_gigid INTEGER)
RETURNS VOID
LANGUAGE plpgsql
AS $$
DECLARE
    venue_capacity INTEGER;
    gig_status VARCHAR(1);
BEGIN
    -- Retrieve the venue capacity and cancellation status for ticket checks.
    SELECT v.capacity, g.gigstatus
    INTO venue_capacity, gig_status
    FROM gig g
    JOIN venue v ON g.venueid = v.venueid
    WHERE g.gigid = p_gigid;

    -- No ticket validation is needed if the gig no longer exists.
    IF NOT FOUND THEN
        RETURN;
    END IF;

    -- Every gig must offer a standard adult ticket.
    IF NOT EXISTS (
        SELECT 1
        FROM gig_ticket
        WHERE gigid = p_gigid AND pricetype = 'A'
    ) THEN
        RAISE EXCEPTION 'Missing adult ticket type for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- BR-8: Count every purchased ticket, including free tickets,
    -- to ensure sales do not exceed the venue capacity.
    IF (
        SELECT COUNT(*)
        FROM ticket
        WHERE gigid = p_gigid
    ) > venue_capacity THEN
        RAISE EXCEPTION 'BR-8: Venue capacity exceeded for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- Purchased costs must match the advertised price.
    -- Cancelled gigs may have zero-cost tickets to represent refunds.
    IF EXISTS (
        SELECT 1
        FROM ticket purchased
        JOIN gig_ticket advertised USING (gigid, pricetype)
        WHERE purchased.gigid = p_gigid
          AND purchased.cost <> advertised.price
          AND NOT (gig_status = 'C' AND purchased.cost = 0)
    ) THEN
        RAISE EXCEPTION 'Inconsistent ticket cost for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;
END;
$$;

-- Revalidate every gig affected by a schedule, ticket, genre or capacity change.
CREATE FUNCTION check_gig_change()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    old_gigid INTEGER;
    new_gigid INTEGER;
    affected_gigid INTEGER;
BEGIN
    -- Acts and venues have no gigid column, so handle their updates first.
    IF TG_TABLE_NAME = 'act' THEN
        -- A genre change may alter the curfew of every gig featuring this act.
        FOR affected_gigid IN
            SELECT DISTINCT gigid FROM act_gig WHERE actid = NEW.actid
        LOOP
            PERFORM validate_gig_schedule(affected_gigid);
        END LOOP;
        RETURN NULL;
    ELSIF TG_TABLE_NAME = 'venue' THEN
        -- A capacity change may invalidate ticket sales at gigs using this venue.
        FOR affected_gigid IN
            SELECT gigid FROM gig WHERE venueid = NEW.venueid
        LOOP
            PERFORM validate_gig_tickets(affected_gigid);
        END LOOP;
        RETURN NULL;
    END IF;

    -- Retrieve the affected gig IDs from OLD and NEW when available.
    -- INSERT has no old row and DELETE has no new row.
    IF TG_OP <> 'INSERT' THEN
        old_gigid := OLD.gigid;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        new_gigid := NEW.gigid;
    END IF;

    -- Revalidate both gigs if a row moves between them.
    -- DISTINCT avoids validating the same gig twice for one row change.
    FOR affected_gigid IN
        SELECT DISTINCT id
        FROM (VALUES (old_gigid), (new_gigid)) AS affected(id)
        WHERE id IS NOT NULL
    LOOP
        -- Run only the validators relevant to the table that changed.
        IF TG_TABLE_NAME IN ('gig', 'act_gig') THEN
            PERFORM validate_gig_schedule(affected_gigid);
        END IF;
        IF TG_TABLE_NAME IN ('gig', 'gig_ticket', 'ticket') THEN
            PERFORM validate_gig_tickets(affected_gigid);
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

-- Defer cross-table checks until multi-step operations are complete.
-- Changes to a gig can affect both its schedule and ticket validity.
CREATE CONSTRAINT TRIGGER check_gig_integrity
AFTER INSERT OR UPDATE OR DELETE ON gig
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

-- Recheck scheduling rules whenever a performance is added, changed or removed.
CREATE CONSTRAINT TRIGGER check_act_gig_integrity
AFTER INSERT OR UPDATE OR DELETE ON act_gig
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

-- Recheck ticket availability and purchased costs when advertised prices change.
CREATE CONSTRAINT TRIGGER check_gig_ticket_integrity
AFTER INSERT OR UPDATE OR DELETE ON gig_ticket
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

-- Recheck capacity and ticket costs whenever a purchase changes.
CREATE CONSTRAINT TRIGGER check_ticket_integrity
AFTER INSERT OR UPDATE OR DELETE ON ticket
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

-- Recheck affected gig schedules when an act's genre changes its possible curfew.
CREATE CONSTRAINT TRIGGER check_act_genre_integrity
AFTER UPDATE OF genre ON act
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
WHEN (OLD.genre IS DISTINCT FROM NEW.genre)
EXECUTE FUNCTION check_gig_change();

-- Recheck ticket sales at affected gigs when venue capacity changes.
CREATE CONSTRAINT TRIGGER check_venue_capacity_integrity
AFTER UPDATE OF capacity ON venue
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
WHEN (OLD.capacity IS DISTINCT FROM NEW.capacity)
EXECUTE FUNCTION check_gig_change();

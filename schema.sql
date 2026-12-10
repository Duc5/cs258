CREATE TABLE act (
    actid SERIAL PRIMARY KEY,
    actname VARCHAR(100) NOT NULL UNIQUE,
    genre VARCHAR(10) NOT NULL,
    standardfee INTEGER NOT NULL CHECK (standardfee >= 0)
);

CREATE TABLE venue (
    venueid SERIAL PRIMARY KEY,
    venuename VARCHAR(100) NOT NULL UNIQUE,
    hirecost INTEGER NOT NULL CHECK (hirecost >= 0),
    capacity INTEGER NOT NULL CHECK (capacity >= 0)
);

CREATE TABLE gig (
    gigid SERIAL PRIMARY KEY,
    venueid INTEGER NOT NULL REFERENCES venue(venueid),
    gigtitle VARCHAR(100) NOT NULL,
    gigdatetime TIMESTAMP NOT NULL,
    gigstatus VARCHAR(1) NOT NULL CHECK (gigstatus IN ('G', 'C')),
    CONSTRAINT valid_gig_start CHECK (
        gigdatetime::TIME BETWEEN TIME '09:00' AND TIME '23:59'
    )
);

CREATE TABLE act_gig (
    actid INTEGER NOT NULL REFERENCES act(actid),
    gigid INTEGER NOT NULL REFERENCES gig(gigid),
    actgigfee INTEGER NOT NULL CHECK (actgigfee >= 0),
    ontime TIMESTAMP NOT NULL,
    duration INTEGER NOT NULL CHECK (duration BETWEEN 15 AND 90),
    -- An act can play several sets. Deferral allows start times to be moved together.
    CONSTRAINT act_gig_pkey PRIMARY KEY (gigid, ontime)
        DEFERRABLE INITIALLY IMMEDIATE
);

CREATE TABLE gig_ticket (
    gigid INTEGER NOT NULL REFERENCES gig(gigid),
    pricetype VARCHAR(2) NOT NULL,
    price INTEGER NOT NULL CHECK (price >= 0),
    PRIMARY KEY (gigid, pricetype),
    CONSTRAINT positive_adult_price CHECK (pricetype <> 'A' OR price > 0)
);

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

-- Derive the full end timestamp of each performance.
CREATE VIEW performance_times AS
SELECT actid, gigid, actgigfee, ontime, duration,
       ontime + duration * INTERVAL '1 minute' AS offtime
FROM act_gig;

-- A gig finishes when its last performance ends.
CREATE VIEW gig_end_times AS
SELECT gigid, MAX(offtime) AS endtime
FROM performance_times
GROUP BY gigid;

-- Join the latest start time back to its performance to identify the act.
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

-- Validate the full line-up after the gig's performances have been scheduled.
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
    SELECT scheduled_gig.gigdatetime, ending.endtime
    INTO gig_start, gig_end
    FROM gig AS scheduled_gig
    LEFT JOIN gig_end_times AS ending USING (gigid)
    WHERE scheduled_gig.gigid = p_gigid;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    SELECT MIN(ontime)
    INTO first_performance
    FROM act_gig
    WHERE gigid = p_gigid;

    IF first_performance IS DISTINCT FROM gig_start THEN
        RAISE EXCEPTION 'BR-7: First performance must start at the advertised time for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- Check each transition for overlap, an invalid break or an uninterrupted repeat.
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

    -- All performances by an act at a gig use the same agreed fee.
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

    IF gig_end < gig_start + INTERVAL '60 minutes' THEN
        RAISE EXCEPTION 'BR-9: Gig % is shorter than 60 minutes',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- The general curfew is 01:00 on the day after the advertised start.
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

    IF gig_end > curfew THEN
        RAISE EXCEPTION 'BR-10: Gig % exceeds its curfew',
            p_gigid USING ERRCODE = '23514';
    END IF;
END;
$$;

-- BR-3: Performers require 60 minutes to travel between venues.
CREATE FUNCTION validate_act_travel(p_gigid INTEGER)
RETURNS VOID
LANGUAGE plpgsql
AS $$
BEGIN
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
          AND p1.ontime < p2.offtime + INTERVAL '60 minutes'
          AND p2.ontime < p1.offtime + INTERVAL '60 minutes'
    ) THEN
        RAISE EXCEPTION 'BR-3: Insufficient act travel time for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;
END;
$$;

-- BR-6: Venues require three hours between non-cancelled gigs.
CREATE FUNCTION validate_venue_schedule(p_gigid INTEGER)
RETURNS VOID
LANGUAGE plpgsql
AS $$
BEGIN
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

-- Validate capacity, available ticket types and purchase consistency.
CREATE FUNCTION validate_gig_tickets(p_gigid INTEGER)
RETURNS VOID
LANGUAGE plpgsql
AS $$
DECLARE
    venue_capacity INTEGER;
    gig_status VARCHAR(1);
BEGIN
    SELECT v.capacity, g.gigstatus
    INTO venue_capacity, gig_status
    FROM gig g
    JOIN venue v ON g.venueid = v.venueid
    WHERE g.gigid = p_gigid;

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

    -- BR-8: Every purchased ticket occupies a place at the venue.
    IF (
        SELECT COUNT(*)
        FROM ticket
        WHERE gigid = p_gigid
    ) > venue_capacity THEN
        RAISE EXCEPTION 'BR-8: Venue capacity exceeded for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;

    -- Purchased prices must match advertised prices unless refunded.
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

    -- An email address identifies a customer across all gigs.
    IF EXISTS (
        SELECT 1
        FROM ticket t1
        JOIN ticket t2 ON t1.customeremail = t2.customeremail
        WHERE t1.gigid = p_gigid
          AND t1.customername <> t2.customername
    ) THEN
        RAISE EXCEPTION 'Inconsistent customer identity for gig %',
            p_gigid USING ERRCODE = '23514';
    END IF;
END;
$$;

-- Revalidate the final state of every gig affected by a row change.
CREATE FUNCTION check_gig_change()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    old_gigid INTEGER;
    new_gigid INTEGER;
    affected_gigid INTEGER;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        old_gigid := OLD.gigid;
    END IF;

    IF TG_OP <> 'DELETE' THEN
        new_gigid := NEW.gigid;
    END IF;

    -- A moved row can affect both its original and its new gig.
    FOR affected_gigid IN
        SELECT DISTINCT id
        FROM (VALUES (old_gigid), (new_gigid)) AS affected(id)
        WHERE id IS NOT NULL
    LOOP
        IF TG_TABLE_NAME IN ('gig', 'act_gig') THEN
            PERFORM validate_gig_schedule(affected_gigid);
            PERFORM validate_act_travel(affected_gigid);
            PERFORM validate_venue_schedule(affected_gigid);
        END IF;

        IF TG_TABLE_NAME IN ('gig', 'gig_ticket', 'ticket') THEN
            PERFORM validate_gig_tickets(affected_gigid);
        END IF;
    END LOOP;

    RETURN NULL;
END;
$$;

-- A genre change can alter the curfew of every gig involving the act.
CREATE FUNCTION check_act_genre_change()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    affected_gigid INTEGER;
BEGIN
    FOR affected_gigid IN
        SELECT DISTINCT gigid
        FROM act_gig
        WHERE actid = NEW.actid
    LOOP
        PERFORM validate_gig_schedule(affected_gigid);
    END LOOP;

    RETURN NULL;
END;
$$;

-- A capacity change can invalidate existing ticket sales.
CREATE FUNCTION check_venue_capacity_change()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    affected_gigid INTEGER;
BEGIN
    FOR affected_gigid IN
        SELECT gigid
        FROM gig
        WHERE venueid = NEW.venueid
    LOOP
        PERFORM validate_gig_tickets(affected_gigid);
    END LOOP;

    RETURN NULL;
END;
$$;

-- Defer cross-table checks until multi-step operations are complete.
CREATE CONSTRAINT TRIGGER check_gig_integrity
AFTER INSERT OR UPDATE OR DELETE ON gig
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

CREATE CONSTRAINT TRIGGER check_act_gig_integrity
AFTER INSERT OR UPDATE OR DELETE ON act_gig
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

CREATE CONSTRAINT TRIGGER check_gig_ticket_integrity
AFTER INSERT OR UPDATE OR DELETE ON gig_ticket
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

CREATE CONSTRAINT TRIGGER check_ticket_integrity
AFTER INSERT OR UPDATE OR DELETE ON ticket
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION check_gig_change();

CREATE CONSTRAINT TRIGGER check_act_genre_integrity
AFTER UPDATE OF genre ON act
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
WHEN (OLD.genre IS DISTINCT FROM NEW.genre)
EXECUTE FUNCTION check_act_genre_change();

CREATE CONSTRAINT TRIGGER check_venue_capacity_integrity
AFTER UPDATE OF capacity ON venue
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
WHEN (OLD.capacity IS DISTINCT FROM NEW.capacity)
EXECUTE FUNCTION check_venue_capacity_change();

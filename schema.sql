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

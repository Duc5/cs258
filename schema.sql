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

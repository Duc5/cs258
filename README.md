# Design Choices

A redesigned schema could address these limitations:

**Bookings and performances.** `(actid, gigid)` determines `actgigfee` but is not a superkey of `act_gig`, since acts can perform repeatedly, violating BCNF. Split into `act_booking(actid, gigid, actgigfee)` keyed by `(actid, gigid)` and `performance(gigid, ontime, actid, duration)` keyed by `(gigid, ontime)`, with a composite foreign key to the booking. The decomposition is lossless because the shared attributes form the booking's primary key, so each performance joins with exactly one booking. Storing fees once prevents inconsistent updates and simplifies BR-4 and Task 5.

**Customer identity.** `customeremail` determines `customername` but is not a superkey of `ticket`, violating BCNF. Introduce `customer(customeremail, customername)` keyed by email, referencing it through a foreign key in `ticket` instead of repeating names. This lossless decomposition prevents inconsistent names and allows corrections without updating every ticket. 

**Refund history.** Keep original purchase costs and introduce `refund(ticketid, amount, refunded_at)` keyed by `ticketid`, referencing the purchase. Full refunds equal original costs. Subtract refunds from payments for net revenue, preserving financial history and distinguishing refunds from free tickets at the cost of an extra join.

**Genre policy.** Introduce `genre_policy(genre, curfew_minutes)` keyed by genre and referenced by a foreign key in `act`. Store minutes after the gig date's midnight (1380 for Rock/Pop, 1500 otherwise). The minimum curfew across participating genres determines the gig's curfew. New genres can then be added without rewriting validation logic.
# Task Implementations

Notation: $A,V,G,P,F,T$ denote act, venue, gig, act_gig, gig_ticket and ticket. $G^+=\sigma_{gigstatus='G'}(G)$. $E$ (`performance_times`) extends $P$ with offtime = ontime + duration minutes. $H$ (`gig_headliners`) joins $P$ to each gig's latest start time (last performance under BR-1). Joins are natural unless specified; $\gamma$ denotes aggregation, $\mathbin{\text{⟕}}$ left join, and arrows name derived attributes. $\pi$ removes duplicates; $\pi^b$ retains them.

Keys and CHECK constraints enforce row integrity. `(gigid, ontime)` allows repeated acts, deferrable uniqueness supports rescheduling. Deferred triggers check completed operations according to the affected table. LAG checks adjacent performances because any overlap implies an adjacent overlap when durations are positive. Other checks cover fees, first start, minimum length, curfews, act travel (60 minutes), venue turnaround (180 minutes), capacity and prices. Cross-gig checks ignore cancelled gigs. Transactions apply all changes or none. Savepoints and explicit validation protect existing transactions. A shared writer lock serialises modifying tasks under READ COMMITTED. Prepared statements bind inputs, SQL processes results.
## Task 1

$$\pi^b_{actname,\operatorname{HHMM}(ontime),\operatorname{HHMM}(offtime)}(A\bowtie\sigma_{gigid=i}(E))$$

HHMM denotes HH24:MI formatting. The view supplies finish timestamps, ordering by the original ontime preserves chronology across midnight. Repeated performances remain separate and intervals appear only as gaps.

## Task 2

$$\pi_{venueid,title,start,'G'}(\sigma_{venuename=v}(V))$$

Title and start are constants in the query. The start is the earliest performance timestamp, regardless of input order or `gigStart`. INSERT SELECT finds the venue and RETURNING provides the generated gig ID. Insert the adult price and batch-insert performances. Deferred triggers check the completed gig. If a transaction is already active, SELECT calls both validators directly without committing, rather than retrieving report data. On failure, all task changes are rolled back.
## Task 3

$$\pi_{gigid,pricetype,price,n,e}(\sigma_{gigid=i\land pricetype=p}(F\bowtie G^+))$$

INSERT SELECT binds the supplied name $n$ and email $e$, using the advertised price without a separate lookup. No matching active gig/price means no purchase. Capacity and cost validation reject inconsistent bookings and rollback preserves the original state.

## Task 4

Let $G_i=\sigma_{gigid=i}(G)$, $B=\pi_{gigid,actid}(\sigma_{gigid=i\land actname=n}(P\bowtie A))$, and $H'=\rho_{hid\leftarrow actid}(H)$.

$$\pi_{gigstatus,actid,\operatorname{COALESCE}(actid=hid,false)}((G_i\mathbin{\text{⟕}} B)\mathbin{\text{⟕}} H')$$

The lookup retains the gig even if the act is absent. DELETE RETURNING gives $R(ontime,duration)$, renamed to rtime and rduration in $R'$. For surviving sets $S$ at this gig, the correlated SUM is equivalent to:
$$M=\gamma_{ontime;SUM(rduration)\to shift}(\sigma_{rtime<ontime}(S\times R'))$$

Move each remaining performance earlier by its calculated shift, leaving those without earlier removed sets unchanged. SQL accounts for repeated sets and retains break lengths, combining adjacent breaks. Validate the new schedule before commit. If invalid, roll back to the savepoint to restore the original line-up before cancelling. Skip rescheduling for headliners or cancelled gigs. Full cancellation sets status C and purchased costs to zero, preserving advertised prices and performances. Otherwise return Task 1. Full cancellation returns:
$$\pi_{customername,customeremail}(\sigma_{gigid=i}(T))$$

DISTINCT deduplicates affected customers; order by name then email.

## Task 5

$$D=\pi_{gigid,actid,actgigfee}(P)$$

$$L=\gamma_{gigid;SUM(actgigfee)\to fee}(D)$$

$$R=\gamma_{gigid;SUM(cost)\to revenue}(T)$$

$$M=\gamma_{gigid;MIN(price)\to price}(\sigma_{price>0}(F))$$

$$J=(((G^+\bowtie V)\mathbin{\text{⟕}} L)\mathbin{\text{⟕}} R)\bowtie M$$

$$\pi_{gigid,\max(0,\lceil(hirecost+\operatorname{COALESCE}(fee,0)-\operatorname{COALESCE}(revenue,0))/price\rceil)}(J)$$

DISTINCT counts each act’s fee once per gig, even for repeated sets. Calculate fees and revenue separately before joining to avoid double counting. Left joins retain unsold gigs, replacing missing totals with zero. Divide the remaining cost by the cheapest positive ticket price using numeric division and round up. Return zero if costs are covered. Order by gigid.
## Task 6

Let $S$ extend $H\bowtie A\bowtie G^+\bowtie T$ with year extracted from gigdatetime.

$$Y=\gamma_{actname,year;COUNT(ticketid)\to sold}(S)$$

$$U=\gamma_{actname;SUM(sold)\to total}(Y)$$

$$Q=Y\cup\pi_{actname,NULL\to year,total\to sold}(U)$$

$$\pi_{actname,\operatorname{COALESCE}(\operatorname{text}(year),'Total'),sold}(Q\bowtie U)$$

The inner ticket join excludes unsold gigs but counts every purchase, including free tickets. UNION ALL adds overall totals to yearly counts. Joining totals again allows sorting by overall sales, then act name. Within each act, order by year with the Total row last.
## Task 7

Let $K$ extend $H\bowtie G^+$ with year.

$$N=\gamma_{actid;\operatorname{COUNT}_{\mathrm{DISTINCT}}(year)\to required}(K)$$

$$C=\gamma_{actid,customeremail,customername;\operatorname{COUNT}_{\mathrm{DISTINCT}}(year)\to attended,COUNT(ticketid)\to bought}(K\bowtie T)$$

$$W=\pi_{actid,customeremail,customername,bought}(\sigma_{attended=required}(C\bowtie N))$$

$$\pi^b_{actname,\operatorname{COALESCE}(customername,'[None]')}((N\bowtie A)\mathbin{\text{⟕}} W)$$

A customer’s attendance years are a subset of the act’s headline years. Equal distinct-year counts therefore mean the customer attended every required year (relational division). Required years include gigs without sales. Group by email to distinguish customers with identical names, assuming consistent identities. A left join retains headliners without regular customers. Order by act name, decreasing purchases, customer name and email.
## Task 8

$$B=\gamma_{AVG(cost)\to avgcost}(T\bowtie G^+)$$

$$J=\pi_{venuename,actname,capacity,\lceil(hirecost+standardfee)/\operatorname{ROUND}(avgcost)\rceil\to needed}(V\times A\times B)$$

$$\pi_{venuename,actname,needed}(\sigma_{needed\leq capacity}(J))$$

Round the average cost of purchased tickets at active gigs, including free tickets. A cross join considers every act–venue pairing. Divide the combined standard act fee and hire cost by this average and round up. Exclude pairings exceeding capacity. Order alphabetically by venue, then decreasing required sales and act name.
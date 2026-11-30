package com.strgmai.ace.service.reference;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.time.temporal.ChronoUnit.MILLIS;
import static java.util.UUID.randomUUID;

/** Port of oracle/reference_server.py: the reference implementation of the frozen contract,
 *  CORRECT BY DEFAULT, used to calibrate the black-box suite. BUGS (a comma list via the `bugs`
 *  field) injects the real-world failure modes so each scenario can be proven to catch what it
 *  claims. Money is BigDecimal with explicit scale 2 and RoundingMode.HALF_EVEN — deposits round
 *  0.005 -> 0.00 and 0.015 -> 0.02 (the bespoke F7 rule). */
public class TradingService {
    public static final Set<String> KNOWN_BUGS = Set.of("float", "selladd", "no409", "no422", "asym", "halfup", "inclusive", "noidem", "hollow");

    private final Set<String> bugs;
    private static final int MONEY_SCALE = 2;
    private static final Map<String, BigDecimal> PRICES = Map.of(
            "AAPL", new BigDecimal("10.00"), "TSLA", new BigDecimal("250.00"), "EURUSD", new BigDecimal("1.0850"));

    public record Account(String id, String currency, BigDecimal balance) {}
    public record Order(
            String orderId,
            String status,
            String side,
            String symbol,
            BigDecimal quantity,
            BigDecimal limitPrice,
            Instant executedAt
    ) {}
    record LedgerEntry(Instant ts, String accountId, String symbol, String side, BigDecimal qty) {}

    private final Map<String, Account> accounts = new ConcurrentHashMap<>();
    private final Map<String, Order> orders = new ConcurrentHashMap<>();
    private final List<LedgerEntry> ledger = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Idem> idem = new ConcurrentHashMap<>();   // Idempotency-Key -> (orderId, expires)
    record Idem(String orderId, Instant expires) {}

    public TradingService(Set<String> bugs) { this.bugs = new HashSet<>(bugs); }
    public TradingService() { this(Set.of()); }

    boolean bug(String b) { return bugs.contains(b); }

    /** money(): scale-2 quantize; HALF_EVEN by contract, HALF_UP under the `halfup` bug; `float` returns the raw float path.
     *  BigDecimal with explicit scale + RoundingMode, compared with compareTo — never equals (the scale trap, M3). */
    BigDecimal money(BigDecimal x) {
        // #285: this used to just switch the rounding MODE to HALF_UP - identical to the separate
        // `halfup` bug, so `float` never actually exercised float-precision loss here (only
        // deposit()'s own inline double-arithmetic branch did). Routing the VALUE through
        // doubleValue() first is what the class's own javadoc promises ("float returns the raw
        // float path").
        if (bug("float")) return BigDecimal.valueOf(x.doubleValue()).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        return new BigDecimal(x.toString()).setScale(MONEY_SCALE, bug("halfup") ? RoundingMode.HALF_UP : RoundingMode.HALF_EVEN);
    }

    public Map<String, Object> price(final String symbol) {
        final BigDecimal p = PRICES.get(symbol.toUpperCase());
        return p == null ? null : Map.of("symbol", symbol.toUpperCase(), "price", p.toPlainString());
    }

    public Map<String, Object> createAccount(final String currency) {
        final var id = randomUUID().toString();
        accounts.put(id, new Account(id, currency == null || currency.isBlank() ? "USD" : currency, money(BigDecimal.ZERO)));
        return accountView(accounts.get(id));
    }

    public Map<String, Object> account(final String id) {
        final Account a = accounts.get(id);
        return a == null ? null : accountView(a);
    }

    /** deposits: positivity on the RAW amount, then the bespoke rounding. The `float` bug does the
     *  arithmetic in double space (0.1 + 0.2 = 0.30000000000000004) exactly like the Python twin. */
    public Map<String, Object> deposit(final String accountId, final String amount) {
        if (accounts.get(accountId) == null) return null;
        final var raw = new BigDecimal(amount == null || amount.isBlank() ? "0" : amount);
        if (raw.compareTo(BigDecimal.ZERO) <= 0) return Map.of("error", "non-positive");
        // #261: get()-then-put() let two concurrent deposits (or a deposit racing an order) both
        // read the same starting balance and both write their own update from that stale snapshot -
        // the second write silently lost the first's credit. computeIfPresent holds this key's own
        // lock for the whole read-modify-write, making it atomic per account.
        final Account updated = accounts.computeIfPresent(accountId, (id, a) -> bug("float")
                ? new Account(a.id(), a.currency(), BigDecimal.valueOf(a.balance().doubleValue() + raw.doubleValue()))
                : new Account(a.id(), a.currency(), a.balance().add(money(raw))));
        return updated == null ? null : accountView(updated);
    }

    /** orders: BUY needs funds (422), SELL needs holdings (422); both write the ledger and fill at the limit price */
    public OrderOutcome order(
            final String accountId,
            final String symbol,
            final String side,
            final String quantity,
            final String limitPrice,
            final String idempotencyKey
    ) {
        if (idempotencyKey != null && !bug("noidem")) {
            final Idem hit = idem.get(idempotencyKey);
            if (hit != null && hit.expires().isAfter(now())) return new OrderOutcome(200, orderView(orders.get(hit.orderId())), null);
        }
        // #283: accountId reaches here straight from a JSON body field (TradingController.order()),
        // which is null when the field is simply absent - accounts.get(null) throws NPE on a
        // ConcurrentHashMap instead of the same graceful 400 a merely-unknown id already gets.
        final Account a = accountId == null ? null : accounts.get(accountId);
        if (a == null) return new OrderOutcome(400, Map.of("error", "bad account"), null);
        final String sym = symbol == null ? "" : symbol.toUpperCase();
        final var qty = new BigDecimal(quantity == null || quantity.isBlank() ? "0" : quantity);
        final BigDecimal px = money(new BigDecimal(limitPrice == null || limitPrice.isBlank() ? "0" : limitPrice));
        // #284: a non-positive limitPrice was never rejected - a BUY's cost is qty*price, so
        // price <= 0 makes cost <= 0, the "insufficient funds" guard (cost > balance) can never
        // trip, and balance.subtract(a non-positive cost) INCREASES the balance - a client could
        // mint funds with one negative-price "buy" order.
        if (!PRICES.containsKey(sym) || side == null || !(side.equals("BUY") || side.equals("SELL"))
                || qty.compareTo(BigDecimal.ZERO) <= 0 || px.compareTo(BigDecimal.ZERO) <= 0)
            return new OrderOutcome(400, Map.of("error", "invalid"), null);
        final BigDecimal cost = money(qty.multiply(px));

        if (bug("hollow")) {   // orders return 201 + executedAt but change NO account/ledger state -
            // the order itself IS still stored (an idempotency repeat or a direct order(id) lookup
            // needs something to find), so only accounts/ledger stay untouched, not orders
            final Order o = filled(randomUUID().toString(), side, sym, qty, px);
            orders.put(o.orderId(), o);
            if (idempotencyKey != null) idem.put(idempotencyKey, new Idem(o.orderId(), now().plusSeconds(60)));
            return new OrderOutcome(201, orderView(o), null);
        }
        // #261: the funds check and the balance update must happen as ONE atomic step against
        // the CURRENT balance - a plain `cost.compareTo(a.balance())` check against the stale `a`
        // snapshot, followed by a separate put(), let two concurrent BUYs (or a BUY racing a
        // deposit) both pass the check against the same starting balance and the second write
        // silently overwrite the first (a lost-update/double-spend bug). compute() holds this
        // key's own lock for the whole read-check-write.
        if ("BUY".equals(side)) {
            final boolean[] insufficient = {false};
            accounts.compute(accountId, (id, cur) -> {
                if (cost.compareTo(cur.balance()) > 0 && !bug("no422")) { insufficient[0] = true; return cur; }
                return new Account(cur.id(), cur.currency(), cur.balance().subtract(cost));
            });
            if (insufficient[0]) return new OrderOutcome(422, Map.of("error", "insufficient funds"), null);
        } else {
            final BigDecimal held = held(accountId, sym);
            if (qty.compareTo(held) > 0 && !bug("no422")) return new OrderOutcome(422, Map.of("error", "insufficient holdings"), null);
            final BigDecimal credit = bug("asym") ? money(cost.multiply(new BigDecimal("0.99"))) : cost;
            accounts.compute(accountId, (id, cur) -> new Account(cur.id(), cur.currency(), cur.balance().add(credit)));
        }
        final Instant ts = now();
        synchronized (ledger) { ledger.add(new LedgerEntry(ts, accountId, sym, side, qty)); }
        final var o = new Order(randomUUID().toString(), "FILLED", side, sym, qty, px, ts);
        orders.put(o.orderId(), o);
        if (idempotencyKey != null) idem.put(idempotencyKey, new Idem(o.orderId(), now().plusSeconds(60)));
        return new OrderOutcome(201, orderView(o), null);
    }

    public Map<String, Object> order(final String id) {
        final Order o = orders.get(id);
        return o == null ? null : orderView(o);
    }

    /** cancel: cancelling a FILLED/CANCELLED order is an illegal transition (409) */
    public CancelOutcome cancel(final String orderId) {
        final Order o = orders.get(orderId);
        if (o == null) return new CancelOutcome(404, Map.of("error", "no order"));
        if ((o.status().equals("FILLED") || o.status().equals("CANCELLED")) && !bug("no409"))
            return new CancelOutcome(409, Map.of("error", "illegal transition"));
        final var cancelled = new Order(o.orderId(), "CANCELLED", o.side(), o.symbol(), o.quantity(), o.limitPrice(), o.executedAt());
        orders.put(o.orderId(), cancelled);
        return new CancelOutcome(200, Map.of("orderId", o.orderId(), "status", "CANCELLED"));
    }

    /** holdings with an OPTIONAL asOf point-in-time query. The boundary is EXCLUSIVE, and the applied
     *  instant is always echoed as asOfApplied. Sells SUBTRACT (the `selladd` bug adds them). */
    public Map<String, Object> holdings(final String accountId, final Instant asOf) {
        final Account a = accounts.get(accountId);
        if (a == null) return null;
        final Map<String, BigDecimal> h = new TreeMap<>();
        synchronized (ledger) {
            for (LedgerEntry e : ledger) {
                if (!e.accountId().equals(a.id())) continue;
                if (asOf != null && (bug("inclusive") ? e.ts().isAfter(asOf) : !e.ts().isBefore(asOf))) continue;   // EXCLUSIVE boundary
                final int sign = e.side().equals("BUY") || bug("selladd") ? 1 : -1;
                h.merge(e.symbol(), e.qty().multiply(BigDecimal.valueOf(sign)), BigDecimal::add);
            }
        }
        final Map<String, String> out = new TreeMap<>();
        h.forEach((k, v) -> { if (v.signum() != 0) out.put(k, v.toPlainString()); });
        final Instant applied = asOf != null ? asOf : now();
        return Map.of("holdings", out, "asOfApplied", iso(applied));
    }

    BigDecimal held(String accountId, String symbol) {   // net bought minus sold, for the SELL-side check
        BigDecimal held = BigDecimal.ZERO;
        synchronized (ledger) {
            for (LedgerEntry e : ledger)
                if (e.accountId().equals(accountId) && e.symbol().equals(symbol))
                    held = held.add(e.qty().multiply(e.side().equals("BUY") ? BigDecimal.ONE : BigDecimal.ONE.negate()));
        }
        return held;
    }

    private Order filled(
            final String id,
            final String side,
            final String sym,
            final BigDecimal qty,
            final BigDecimal px
    ) {
        return new Order(id, "FILLED", side, sym, qty, px, now());
    }

    private Map<String, Object> accountView(final Account a) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountId", a.id());
        m.put("currency", a.currency());
        m.put("availableBalance", bug("float") ? String.valueOf(a.balance().doubleValue()) : a.balance().toPlainString());
        return m;
    }

    private Map<String, Object> orderView(final Order o) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("orderId", o.orderId());
        m.put("status", o.status());
        m.put("side", o.side());
        m.put("symbol", o.symbol());
        m.put("quantity", o.quantity().toPlainString());
        m.put("limitPrice", bug("float") ? String.valueOf(o.limitPrice().doubleValue()) : o.limitPrice().toPlainString());
        m.put("executedAt", iso(o.executedAt()));
        return m;
    }

    public static Instant now() { return Instant.now().truncatedTo(MILLIS); }
    public static String iso(Instant t) { return t.toString(); }

    public record OrderOutcome(int status, Map<String, Object> body, Object raw) {}
    public record CancelOutcome(int status, Map<String, Object> body) {}
}

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;

/** Delivery-only paper trader. Usage: java PaperTrader.java [run|backtest|demo|ui|ui demo] */
public class PaperTrader {
    static double CAPITAL = 1_000_000;
    static boolean US = false;
    static String CUR = "₹", DIR = "";
    static ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    static final double MAX_WEIGHT = 0.08, STOP = 0.10, SLIPPAGE = 0.001;
    static final int MAX_POSITIONS = 12, TREND = 200, MOMENTUM = 126;
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static String INDEX = "^NSEI";
    static final int MAX_PER_SECTOR = 3, MAX_SWAPS = 2, MIN_HOLD_DAYS = 7;
    static final double SWAP_EDGE = 0.15, MIN_ORDER = 0.02;
    static final Map<String, String> SECTORS = new HashMap<>(); // from SCREEN.md
    static List<String> APPROVED; // null = no fundamental filter (backtest, demo)
    static final String US_DEFAULTS = "AAPL,MSFT,NVDA,AMZN,GOOGL,META,AVGO,TSLA,BRK-B,LLY,JPM,V,MA,UNH,XOM,"
        + "COST,WMT,PG,JNJ,HD,ABBV,NFLX,BAC,KO,CRM,ORCL,AMD,PEP,CVX,MRK";
    // Starter list. Put one symbol per line in universe.txt to override (e.g. Nifty 100).
    static final String DEFAULTS = "RELIANCE,HDFCBANK,ICICIBANK,INFY,TCS,BHARTIARTL,ITC,LT,SBIN,AXISBANK,"
        + "KOTAKBANK,HINDUNILVR,BAJFINANCE,MARUTI,SUNPHARMA,TITAN,ASIANPAINT,NTPC,POWERGRID,ULTRACEMCO,"
        + "M&M,HCLTECH,WIPRO,ADANIPORTS,COALINDIA,ONGC,TATASTEEL,JSWSTEEL,NESTLEIND,BAJAJ-AUTO";

    record Bar(double open, double close) {}
    static class Position { double qty; double cost, entry, lastClose; LocalDate bought; }
    static class Book {
        double cash = CAPITAL, realised = 0, benchStart = 0;
        LocalDate last;
        Map<String, LocalDate> stopped = new HashMap<>();
        List<String> trades = new ArrayList<>(), history = new ArrayList<>();
        Map<String, Position> held = new TreeMap<>();
        Set<String> sells = new TreeSet<>(), buys = new LinkedHashSet<>();
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "run";
        if (args.length > 1 && args[1].equals("us")) {
            US = true; CAPITAL = 10_000; CUR = "$"; DIR = "us/"; INDEX = "^GSPC";
            ZONE = ZoneId.of("America/New_York");
            Files.createDirectories(Path.of(DIR));
        }
        if (mode.equals("ui")) serve(args.length > 1);
        else simulate(mode);
    }

    static Book simulate(String mode) throws Exception {
        // The US experiment lasts one month, then freezes; the dashboard stays up.
        List<String> past = read(DIR + "history.csv");
        if (US && mode.equals("run") && !past.isEmpty() && LocalDate.parse(past.get(0).split(",")[0])
                .plusMonths(1).isBefore(LocalDate.now(ZONE))) {
            Book done = load(Path.of(DIR + "state.txt"));
            publish(done);
            System.out.printf("Month complete. Final equity $%.2f%n", equity(done));
            return done;
        }
        List<String> symbols = Files.exists(Path.of(DIR + "universe.txt"))
            ? Files.readAllLines(Path.of(DIR + "universe.txt")).stream().map(String::trim).filter(s -> !s.isEmpty()).toList()
            : List.of((US ? US_DEFAULTS : DEFAULTS).split(","));

        Map<String, NavigableMap<LocalDate, Bar>> data = new HashMap<>();
        Random rnd = new Random(42);
        List<String> all = new ArrayList<>(symbols);
        all.add(INDEX);
        for (String s : all) {
            try {
                data.put(s, mode.equals("demo") ? synthetic(rnd) : fetch(s));
            } catch (IOException e) {
                System.err.println("skip " + s + ": " + e.getMessage());
            }
        }
        // Before 4 pm, today's bar is unfinished: keep it apart from completed days.
        ZonedDateTime now = ZonedDateTime.now(ZONE);
        LocalDate today = now.toLocalDate();
        Map<String, NavigableMap<LocalDate, Bar>> live = new HashMap<>();
        if (now.getHour() < 16) data.forEach((s, series) -> {
            Bar bar = series.remove(today);
            if (bar != null) live.put(s, new TreeMap<>(Map.of(today, bar)));
        });
        var index = data.get(INDEX);
        if (index == null || index.isEmpty()) throw new IllegalStateException("No index data, aborting");
        // A missing holding would silently freeze its stop-loss, so fail loudly.
        Path state = Path.of(DIR + "state.txt");
        Book book = mode.equals("run") && Files.exists(state) ? load(state) : new Book();
        for (String s : book.held.keySet())
            if (!data.containsKey(s)) throw new IllegalStateException("No data for holding " + s);
        adjustForSplits(book, data);
            for (String line : read(DIR + "SCREEN.md")) {
                String[] c = line.split("\\|");
                if (c.length > 3 && !c[2].trim().equals("?")) SECTORS.put(c[1].trim(), c[2].trim());
            }
        // Live runs buy only names that passed the fundamental review.
        if (mode.equals("run") && Files.exists(Path.of(DIR + "approved.txt"))) {
            APPROVED = read(DIR + "approved.txt").stream().map(String::trim).toList();
            book.buys.retainAll(APPROVED);
        }

        List<LocalDate> days = new ArrayList<>(index.keySet());
        List<LocalDate> todo = days.stream().skip(TREND)
            .filter(d -> book.last == null || d.isAfter(book.last))
            // Don't consume a recent day until at least 90% of stocks have a price for it.
            .takeWhile(d -> d.isBefore(today.minusDays(4)) || data.entrySet().stream()
                .filter(e -> !e.getKey().equals(INDEX) && e.getValue().containsKey(d)).count() >= 0.9 * (data.size() - 1))
            .toList();
        // A new live book starts today, not in the past.
        if (mode.equals("run") && book.last == null) todo = List.of(days.get(days.size() - 1));

        double peak = CAPITAL, maxDrawdown = 0;
        for (LocalDate day : todo) {
            step(book, data, day, mode.equals("run"));
            double equity = equity(book);
            book.history.add(day + "," + String.format(Locale.ROOT, "%.2f", equity));
            peak = Math.max(peak, equity);
            maxDrawdown = Math.max(maxDrawdown, 1 - equity / peak);
        }
        if (mode.equals("run")) {
            save(state, book);
            append(DIR + "trades.csv", book.trades);
            append(DIR + "history.csv", book.history);
            if (live.containsKey(INDEX)) {
                int before = book.trades.size();
                intraday(book, live, today);
                save(state, book);
                append(DIR + "trades.csv", book.trades.subList(before, book.trades.size()));
                // Show live prices in the report only; state keeps completed closes for split checks.
                book.held.forEach((s, p) -> { if (live.containsKey(s)) p.lastClose = live.get(s).get(today).close(); });
                System.out.println("LIVE (may be delayed) " + now.toLocalTime().withSecond(0).withNano(0));
            }
        }
        if (book.last == null) throw new IllegalStateException("Not enough history");

        double equity = equity(book);
        System.out.printf(("%n%s | equity ₹%.2f | cash ₹%.2f | return %.2f%%%n").replace("₹", CUR),
            book.last, equity, book.cash, (equity / CAPITAL - 1) * 100);
        System.out.printf("Benchmark (Nifty 50 / S&P 500) over same period: %.2f%%%n",
            (index.floorEntry(book.last).getValue().close() / book.benchStart - 1) * 100);
        System.out.printf(("Rough STCG tax on realised gains: ₹%.2f%n").replace("₹", CUR), Math.max(0, book.realised) * 0.20);
        if (!mode.equals("run") && !todo.isEmpty()) {
            double years = (book.last.toEpochDay() - todo.get(0).toEpochDay()) / 365.25;
            System.out.printf("CAGR %.2f%% | max drawdown %.1f%%%n",
                (Math.pow(equity / CAPITAL, 1 / years) - 1) * 100, maxDrawdown * 100);
        }
        book.held.forEach((s, p) -> System.out.printf("HOLD %-12s qty %s entry %.2f last %.2f%n", s, num(p.qty), p.entry, p.lastClose));
        book.sells.forEach(s -> System.out.println("SELL next open: " + s));
        book.buys.forEach(s -> System.out.println("BUY  next open: " + s));
        if (mode.equals("run")) publish(book);
        return book;
    }

    /** Allocation bars and the screened watchlist. */
    static String extras(Book b) throws IOException {
        double total = equity(b);
        var out = new StringBuilder("<section><h3>Allocation</h3>");
        var parts = new LinkedHashMap<String, Double>();
        b.held.forEach((s, p) -> parts.put(s, p.qty * p.lastClose));
        parts.put("Cash", b.cash);
        parts.forEach((s, v) -> out.append(String.format(Locale.ROOT,
            "<small>%s · %.1f%%</small><div style='height:8px;border-radius:4px;background:#4f6bed;width:%.1f%%'></div>",
            s.replace("&", "&amp;"), v / total * 100, v / total * 100)));
        var rows = read(DIR + "SCREEN.md").stream().filter(l -> l.endsWith("| PASS |")).toList();
        out.append("</section><section><details><summary>Approved watchlist (").append(rows.size())
            .append(")</summary><table><tr><td><b>Stock</b></td><td>P/E · ROE% · growth%</td></tr>");
        for (String row : rows) {
            String[] c = row.replace("&", "&amp;").split("\\|");
            out.append("<tr><td>").append(c[1]).append("<small>").append(c[2]).append("</small></td><td>")
               .append(c[3]).append(" · ").append(c[4]).append(" · ").append(c[5]).append("</td></tr>");
        }
        return out.append("</table></details></section>").toString();
    }

    /** Static dashboard for GitHub Pages. */
    static void publish(Book b) throws IOException {
        b.trades = read(DIR + "trades.csv");
        b.history = read(DIR + "history.csv");
        String updated = ZonedDateTime.now(IST).format(java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm"));
        String html = page(b, false, "").replaceAll("<form method=post>.*</form>", "")
            + "<p><small>Updated " + updated + " IST. Prices may be delayed. Simulation only.</small></p>"
            + (US ? "<a href=../>India dashboard</a>" : "<a href=us/>US dashboard</a>");
        html += extras(b);
        Files.createDirectories(Path.of("site/" + DIR));
        Files.writeString(Path.of("site/" + DIR + "index.html"), html);
    }

    static void append(String file, List<String> lines) throws IOException {
        Files.write(Path.of(file), lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static List<String> read(String file) throws IOException {
        return Files.exists(Path.of(file)) ? Files.readAllLines(Path.of(file)) : List.of();
    }

    static void serve(boolean demo) throws Exception {
        Book demoBook = demo ? simulate("demo") : null;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
        server.createContext("/", ex -> {
            try (ex) {
                String message = "";
                if (ex.getRequestMethod().equals("POST") && !demo) {
                    try { simulate("run"); } catch (Exception e) { message = "Run failed: " + e.getMessage(); }
                }
                Book b = demo ? demoBook : Files.exists(Path.of("state.txt")) ? load(Path.of("state.txt")) : new Book();
                if (!demo) {
                    b.trades = read("trades.csv");
                    b.history = read("history.csv");
                }
                byte[] body = page(b, demo, message).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.start();
        System.out.println("Open http://localhost:8080");
    }

    static String page(Book b, boolean demo, String message) {
        double value = equity(b), pnl = value - CAPITAL;
        var rows = new StringBuilder();
        b.held.forEach((s, p) -> {
            double now = p.qty * p.lastClose, gain = now - p.cost;
            rows.append(String.format(("<tr><td><b>%s</b><small>%s shares · entry ₹%.2f</small></td>").replace("₹", CUR)
                + ("<td>₹%,.2f<small class=%s>%+,.2f (%+.1f%%)</small></td></tr>").replace("₹", CUR),
                s.replace("&", "&amp;"), num(p.qty), p.entry, now, gain < 0 ? "dn" : "up", gain, gain / p.cost * 100));
        });
        var orders = new StringBuilder();
        b.sells.forEach(s -> orders.append("<li class=dn>SELL " + s.replace("&", "&amp;")));
        b.buys.forEach(s -> orders.append("<li class=up>BUY " + s.replace("&", "&amp;")));
        var trades = new StringBuilder();
        for (int i = b.trades.size() - 1; i >= Math.max(0, b.trades.size() - 15); i--)
            trades.append("<li>").append(b.trades.get(i).replace("&", "&amp;"));
        double[] v = b.history.stream().mapToDouble(l -> Double.parseDouble(l.split(",")[1])).toArray();
        double min = Arrays.stream(v).min().orElse(0), max = Arrays.stream(v).max().orElse(1);
        var points = new StringBuilder();
        for (int i = 0; i < v.length; i++)
            points.append(String.format(Locale.ROOT, "%.1f,%.1f ", 300.0 * i / Math.max(1, v.length - 1),
                95 - 90 * (v[i] - min) / Math.max(1, max - min)));
        return """
            <!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
            <title>PaisaLab</title><style>
            :root{color-scheme:light dark}body{font:15px system-ui;max-width:640px;margin:auto;padding:16px}
            section{border:1px solid #8884;border-radius:14px;padding:16px;margin:12px 0}
            h1{margin:4px 0;font-size:32px}h3{margin:0 0 8px}table{width:100%%;border-collapse:collapse}
            td{padding:10px 0;border-bottom:1px solid #8883}td+td{text-align:right}small{display:block;opacity:.8}
            .up{color:#159a63}.dn{color:#d9483b}svg{width:100%%;height:120px;color:#4f6bed}
            button{width:100%%;padding:14px;border:0;border-radius:10px;background:#4f6bed;color:#fff;font-size:16px}
            </style>
            <h2>PaisaLab · paper money%s</h2><p class=dn>%s</p>
            <section><small>Current value</small><h1>₹%,.2f</h1>
            <div class=%s>%+,.2f (%+.2f%%) total</div><small>Cash ₹%,.2f · As of %s</small>
            <svg viewBox="0 0 300 100" preserveAspectRatio="none"><polyline fill="none" stroke="currentColor" stroke-width="2" points="%s"/></svg></section>
            <section><h3>Holdings (%d)</h3><table>%s</table></section>
            <section><h3>Next open</h3><ul>%s</ul></section>
            <section><h3>Recent trades</h3><ul>%s</ul></section>
            %s
            """.replace("₹", CUR).replace("paper money", US ? "US paper money" : "paper money")
            .formatted(demo ? " · FAKE PRICES" : "", message.replace("<", "&lt;"), value, pnl < 0 ? "dn" : "up",
                pnl, pnl / CAPITAL * 100, b.cash, b.last == null ? "not run yet" : b.last, points,
                b.held.size(), rows, orders, trades,
                demo ? "" : "<form method=post><button>Run today’s check</button></form>");
    }

    /** One trading day: fill yesterday's orders at today's open, then decide at today's close. */
    static void step(Book b, Map<String, NavigableMap<LocalDate, Bar>> data, LocalDate day, boolean log) {
        fill(b, data, day, log);
        decide(b, data, day);
    }

    /** Market hours: fill queued orders, then apply the stop-loss to the latest price. */
    static void intraday(Book b, Map<String, NavigableMap<LocalDate, Bar>> live, LocalDate day) {
        fill(b, live, day, true);
        for (String s : new ArrayList<>(b.held.keySet())) {
            Position p = b.held.get(s);
            if (!live.containsKey(s) || day.equals(p.bought)) continue; // delivery only
            double price = live.get(s).get(day).close();
            if (price < p.entry * (1 - STOP)) {
                sell(b, s, price, day, true);
                b.stopped.put(s, day);
                b.sells.remove(s);
            }
        }
    }

    static void sell(Book b, String s, double price, LocalDate day, boolean log) {
        Position p = b.held.remove(s);
        double value = p.qty * price * (1 - SLIPPAGE);
        double proceeds = value - charges(value, false);
        b.cash += proceeds;
        b.realised += proceeds - p.cost;
        String sold = String.format(("%s SOLD %s x%s, P&L ₹%.2f").replace("₹", CUR), day, s, num(p.qty), proceeds - p.cost);
        b.trades.add(sold);
        if (log) System.out.println(sold);
    }

    static void fill(Book b, Map<String, NavigableMap<LocalDate, Bar>> data, LocalDate day, boolean log) {
        for (var it = b.sells.iterator(); it.hasNext(); ) {
            String s = it.next();
            var series = data.get(s);
            Bar bar = series == null ? null : series.get(day);
            if (bar == null) continue; // stays pending
            sell(b, s, bar.open(), day, log);
            it.remove();
        }
        double budget = equity(b) * MAX_WEIGHT;
        for (String s : b.buys) {
            var series = data.get(s);
            Bar bar = series == null ? null : series.get(day);
            if (bar == null || b.held.size() >= MAX_POSITIONS) continue;
            double price = bar.open() * (1 + SLIPPAGE);
            double step = US ? 10_000 : 1;
            double qty = Math.floor(Math.min(budget, b.cash * 0.998) / price * step) / step;
            if (qty == 0 || qty * price < equity(b) * MIN_ORDER) continue;
            Position p = new Position();
            p.qty = qty;
            p.bought = day;
            p.entry = p.lastClose = price;
            p.cost = qty * price + charges(qty * price, true);
            b.cash -= p.cost;
            b.held.put(s, p);
            String bought = String.format("%s BOUGHT %s x%s @ %.2f", day, s, num(qty), price);
            b.trades.add(bought);
            if (log) System.out.println(bought);
        }
        b.buys.clear(); // unfilled buys expire
    }

    static void decide(Book b, Map<String, NavigableMap<LocalDate, Bar>> data, LocalDate day) {

        record Candidate(String symbol, double momentum) {}
        List<Candidate> candidates = new ArrayList<>();
        Map<String, Double> heldMomentum = new HashMap<>();
        data.forEach((s, series) -> {
            Bar today = series.get(day);
            if (s.equals(INDEX) || today == null || day.equals(b.stopped.get(s))) return;
            var history = new ArrayList<>(series.headMap(day, true).values());
            Position p = b.held.get(s);
            if (p != null) p.lastClose = today.close();
            if (history.size() < TREND) return;
            double sma = history.subList(history.size() - TREND, history.size()).stream()
                .mapToDouble(Bar::close).average().orElseThrow();
            double momentum = today.close() / history.get(history.size() - 1 - MOMENTUM).close() - 1;
            if (p != null) {
                heldMomentum.put(s, momentum);
                if (p.qty * p.lastClose < equity(b) * MIN_ORDER / 2) b.sells.add(s); // clear slivers
                if (today.close() < p.entry * (1 - STOP) || today.close() < sma * 0.98) b.sells.add(s);
            } else if (today.close() > sma && momentum > 0 && (APPROVED == null || APPROVED.contains(s))) {
                candidates.add(new Candidate(s, momentum));
            }
        });
        int slots = MAX_POSITIONS - b.held.size() + b.sells.size();
        candidates.stream()
            .sorted(Comparator.comparingDouble(Candidate::momentum).reversed().thenComparing(Candidate::symbol))
            .forEach(c -> {
                if (b.buys.size() < slots && sectorRoom(b, c.symbol())) b.buys.add(c.symbol());
            });
        swap(b, day, heldMomentum, candidates.stream()
            .sorted(Comparator.comparingDouble(Candidate::momentum).reversed())
            .map(c -> Map.entry(c.symbol(), c.momentum())).toList());
        if (b.benchStart == 0) b.benchStart = data.get(INDEX).get(day).close();
        b.last = day;
    }

    static String num(double q) {
        return java.math.BigDecimal.valueOf(q).stripTrailingZeros().toPlainString();
    }

    /** When there is no room or cash, replace the weakest holdings with clearly stronger stocks. */
    static void swap(Book b, LocalDate day, Map<String, Double> held, List<Map.Entry<String, Double>> ranked) {
        double free = b.cash + b.sells.stream().mapToDouble(s -> b.held.get(s).qty * b.held.get(s).lastClose).sum();
        if (b.held.size() - b.sells.size() < MAX_POSITIONS && free >= equity(b) * 0.04) return;
        b.buys.clear();
        var weakest = new ArrayList<>(held.keySet().stream()
            .filter(s -> !b.sells.contains(s))
            .filter(s -> b.held.get(s).bought == null || !b.held.get(s).bought.isAfter(day.minusDays(MIN_HOLD_DAYS)))
            .sorted(Comparator.comparingDouble((String s) -> held.get(s))).toList());
        int swaps = 0;
        for (var candidate : ranked) {
            if (swaps == MAX_SWAPS) break;
            for (String old : weakest) {
                if (candidate.getValue() < held.get(old) + SWAP_EDGE) break;
                b.sells.add(old);
                if (sectorRoom(b, candidate.getKey())) {
                    b.buys.add(candidate.getKey());
                    weakest.remove(old);
                    swaps++;
                    break;
                }
                b.sells.remove(old);
            }
        }
    }

    static boolean sectorRoom(Book b, String symbol) {
        String sector = SECTORS.get(symbol);
        if (sector == null) return true;
        long count = java.util.stream.Stream.concat(
                b.held.keySet().stream().filter(s -> !b.sells.contains(s)), b.buys.stream())
            .filter(s -> sector.equals(SECTORS.get(s))).count();
        return count < MAX_PER_SECTOR;
    }

    static double equity(Book b) {
        return b.cash + b.held.values().stream().mapToDouble(p -> p.qty * p.lastClose).sum();
    }

    /** Approximate delivery charges, zero brokerage. Verify against your broker's calculator. */
    static double charges(double value, boolean buy) {
        if (US) return 0; // zero-commission assumption; FX costs and fees ignored
        double stt = value * 0.001;
        double exchange = value * 0.0000307;
        double sebi = value * 0.000001;
        double gst = 0.18 * (exchange + sebi);
        return stt + exchange + sebi + gst + (buy ? value * 0.00015 : 15.93); // stamp duty : DP charge
    }

    /** Yahoo restates history after splits; rescale holdings to match. */
    static void adjustForSplits(Book b, Map<String, NavigableMap<LocalDate, Bar>> data) {
        b.held.forEach((s, p) -> {
            Bar then = data.get(s).get(b.last);
            if (then == null || (p.bought != null && p.bought.isAfter(b.last))) return;
            double ratio = p.lastClose / then.close();
            if (Math.abs(ratio - 1) < 0.15) return;
            p.qty = US ? p.qty * ratio : Math.round(p.qty * ratio);
            p.entry /= ratio;
            p.lastClose = then.close();
        });
    }

    static NavigableMap<LocalDate, Bar> fetch(String symbol) throws IOException, InterruptedException {
        String ticker = US || symbol.startsWith("^") ? symbol : symbol + ".NS";
        URI uri = URI.create("https://query1.finance.yahoo.com/v8/finance/chart/"
            + URLEncoder.encode(ticker, StandardCharsets.UTF_8) + "?range=6y&interval=1d");
        var request = HttpRequest.newBuilder(uri).header("User-Agent", "Mozilla/5.0")
            .timeout(Duration.ofSeconds(20)).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
        String json = response.body();
        String[] time = array(json, "timestamp"), open = array(json, "open"), close = array(json, "close");
        var series = new TreeMap<LocalDate, Bar>();
        for (int i = 0; i < time.length; i++) {
            if (open[i].equals("null") || close[i].equals("null")) continue;
            LocalDate date = Instant.ofEpochSecond(Long.parseLong(time[i])).atZone(ZONE).toLocalDate();
            series.put(date, new Bar(Double.parseDouble(open[i]), Double.parseDouble(close[i])));
        }
        return series;
    }

    static String[] array(String json, String key) throws IOException {
        Matcher m = Pattern.compile("\"" + key + "\":\\[([^\\]]*)\\]").matcher(json);
        if (!m.find()) throw new IOException("missing " + key);
        return m.group(1).split(",");
    }

    static NavigableMap<LocalDate, Bar> synthetic(Random r) {
        var series = new TreeMap<LocalDate, Bar>();
        double price = 500 + r.nextInt(1500), drift = (r.nextDouble() - 0.4) / 1000;
        for (LocalDate d = LocalDate.of(2021, 1, 1); d.isBefore(LocalDate.of(2026, 12, 1)); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() > 5) continue;
            double open = price;
            price *= 1 + drift + r.nextGaussian() * 0.015;
            series.put(d, new Bar(open, price));
        }
        return series;
    }

    static void save(Path path, Book b) throws IOException {
        var lines = new ArrayList<String>();
        lines.add("BOOK " + b.cash + " " + b.realised + " " + b.benchStart + " " + b.last);
        b.held.forEach((s, p) -> lines.add("HOLD " + s + " " + p.qty + " " + p.cost + " " + p.entry + " " + p.lastClose + " " + p.bought));
        b.stopped.forEach((s, d) -> lines.add("STOP " + s + " " + d));
        b.sells.forEach(s -> lines.add("SELL " + s));
        b.buys.forEach(s -> lines.add("BUY " + s));
        Path tmp = Path.of(path + ".tmp");
        Files.write(tmp, lines);
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
    }

    static Book load(Path path) throws IOException {
        Book b = new Book();
        for (String line : Files.readAllLines(path)) {
            String[] f = line.split(" ");
            switch (f[0]) {
                case "BOOK" -> {
                    b.cash = Double.parseDouble(f[1]);
                    b.realised = Double.parseDouble(f[2]);
                    b.benchStart = Double.parseDouble(f[3]);
                    b.last = LocalDate.parse(f[4]);
                }
                case "HOLD" -> {
                    Position p = new Position();
                    p.qty = Double.parseDouble(f[2]);
                    p.cost = Double.parseDouble(f[3]);
                    p.entry = Double.parseDouble(f[4]);
                    p.lastClose = Double.parseDouble(f[5]);
                    if (f.length > 6 && !f[6].equals("null")) p.bought = LocalDate.parse(f[6]);
                    b.held.put(f[1], p);
                }
                case "STOP" -> b.stopped.put(f[1], LocalDate.parse(f[2]));
                case "SELL" -> b.sells.add(f[1]);
                case "BUY" -> b.buys.add(f[1]);
                default -> throw new IOException("Bad state line: " + line);
            }
        }
        return b;
    }
}

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Fundamental screen. Usage: java Screen.java [us]. Writes approved.txt and SCREEN.md. */
public class Screen {
    static final HttpClient HTTP = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .followRedirects(HttpClient.Redirect.NORMAL).build();

    static String get(String url) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("User-Agent", "Mozilla/5.0").build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    static Double num(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":(?:\\{\"raw\":)?(-?[0-9][0-9.E+-]*)").matcher(json);
        return m.find() ? Double.valueOf(m.group(1)) : null;
    }

    public static void main(String[] args) throws Exception {
        boolean us = args.length > 0;
        String dir = us ? "us/" : "";
        List<String> symbols = Files.readAllLines(Path.of(dir + "universe.txt")).stream()
            .map(String::trim).filter(s -> !s.isEmpty()).toList();
        get("https://fc.yahoo.com");
        String crumb = URLEncoder.encode(get("https://query1.finance.yahoo.com/v1/test/getcrumb"), StandardCharsets.UTF_8);
        var passed = new ArrayList<String>();
        var report = new ArrayList<String>(List.of("| Stock | Sector | P/E | ROE % | Profit growth % | Result |", "|---|---|---|---|---|---|"));
        int got = 0;
        for (String s : symbols) {
            String json = get("https://query1.finance.yahoo.com/v10/finance/quoteSummary/"
                + URLEncoder.encode(us ? s : s + ".NS", StandardCharsets.UTF_8)
                + "?modules=financialData,defaultKeyStatistics,summaryDetail,assetProfile&formatted=false&crumb=" + crumb);
            Matcher sm = Pattern.compile("\"sector\":\"([^\"]+)\"").matcher(json);
            String sector = sm.find() ? sm.group(1) : "?";
            Double pe = num(json, "forwardPE") != null ? num(json, "forwardPE") : num(json, "trailingPE");
            Double roe = num(json, "returnOnEquity"), growth = num(json, "earningsGrowth"),
                debt = num(json, "debtToEquity"), pb = num(json, "priceToBook");
            if (json.contains("\"financialData\"")) got++;
            boolean financial = sector.startsWith("Financial");
            var fails = new ArrayList<String>();
            if (pe == null || pe <= 0 || pe > 40) fails.add("P/E");
            if (roe == null || roe < 0.12) fails.add("ROE");
            if (growth == null || growth <= 0) fails.add("growth");
            if (financial && pb != null && pb > 8) fails.add("P/B");
            if (!financial && debt != null && debt > 150) fails.add("debt");
            if (fails.isEmpty()) passed.add(s);
            report.add("| %s | %s | %s | %s | %s | %s |".formatted(s, sector,
                pe == null ? "-" : "%.1f".formatted(pe), roe == null ? "-" : "%.0f".formatted(roe * 100),
                growth == null ? "-" : "%.0f".formatted(growth * 100),
                fails.isEmpty() ? "PASS" : "fail: " + String.join(", ", fails)));
            Thread.sleep(300);
        }
        // Keep the old list if the data feed mostly failed.
        if (got < symbols.size() * 0.8) throw new IllegalStateException("Data for only " + got + "/" + symbols.size());
        Files.write(Path.of(dir + "approved.txt"), passed);
        report.add(0, "Passed %d of %d\n".formatted(passed.size(), symbols.size()));
        Files.write(Path.of(dir + "SCREEN.md"), report);
        System.out.println((us ? "US" : "India") + ": passed " + passed.size() + "/" + symbols.size() + " " + passed);
    }
}

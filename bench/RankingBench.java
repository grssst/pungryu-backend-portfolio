package kr.pungryu;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Run locally against generated rows only. Compare complete page reads, including JDBC and COUNT. */
public final class RankingBench {
    static final String BEFORE = """
        SELECT RANK() OVER (ORDER BY mm DESC),nickname,mm,amount,area,caught
        FROM angler_best WHERE fish=? ORDER BY mm DESC,caught,rowid LIMIT ? OFFSET ?
        """;
    // Mirror the length branch of CatchRecords.page only for plan inspection.
    // The timed path and parity checks below always use the actual implementation.
    static void explain(Connection db, String label, String sql, int... values) throws SQLException {
        System.out.println("PLAN "+label);
        try (var stmt=db.prepareStatement("EXPLAIN QUERY PLAN "+sql)) {
            for (int i=0; i<values.length; i++) stmt.setInt(i+1, values[i]);
            try (var rows=stmt.executeQuery()) {
                while (rows.next()) System.out.println("  "+rows.getString("detail"));
            }
        }
    }
    static CatchRecords.Page baseline(String url, int page) throws SQLException {
        try (var db = DriverManager.getConnection(url)) {
            db.setAutoCommit(false);
            long total;
            try (var count=db.prepareStatement("SELECT COUNT(*) FROM angler_best WHERE fish=?")) {
                count.setInt(1, 2);
                try (var result=count.executeQuery()) { result.next(); total=result.getLong(1); }
            }
            var list=new ArrayList<CatchRecords.Row>();
            try (var stmt=db.prepareStatement(BEFORE)) {
                stmt.setInt(1, 2);
                stmt.setInt(2, CatchRecords.PAGE_SIZE);
                stmt.setLong(3, (long)page*CatchRecords.PAGE_SIZE);
                try (var r=stmt.executeQuery()) {
                    while (r.next()) list.add(new CatchRecords.Row(r.getLong(1),r.getString(2),
                        r.getInt(3)/10.0,r.getLong(4),r.getInt(5),r.getLong(6)));
                }
            }
            db.commit();
            return new CatchRecords.Page(list, total);
        }
    }

    public static void main(String[] args) throws Exception {
        var file=Files.createTempFile("pungryu-sample-", ".db");
        try {
            var url="jdbc:sqlite:"+file;
            var records=new CatchRecords(url);
            try (var db=DriverManager.getConnection(url);var s=db.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("""
                    WITH RECURSIVE gen(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM gen WHERE i<50000)
                    INSERT INTO angler_best SELECT 2,'player'||i,'sample'||i,
                      150+(i*79)%937,1+i%317,i%4,1000000+i/5 FROM gen
                    """);
                try(var rs=s.executeQuery("SELECT sqlite_version()")){
                    rs.next();
                    System.out.println("SQLite "+rs.getString(1)+", Java "+Runtime.version()+", "+System.getProperty("os.name"));
                }
                explain(db,"window",BEFORE,2,CatchRecords.PAGE_SIZE,0);
                explain(db,"page","""
                    SELECT nickname,mm,amount,area,caught FROM angler_best
                    WHERE fish=? ORDER BY mm DESC,caught,rowid LIMIT ? OFFSET ?
                    """,2,CatchRecords.PAGE_SIZE,0);
                explain(db,"higher","SELECT COUNT(*) FROM angler_best WHERE fish=? AND mm>?",2,510);
                explain(db,"total","SELECT COUNT(*) FROM angler_best WHERE fish=?",2);
            }
            for (int page:new int[]{0, 249, 2499}) {
                var expected=baseline(url,page);
                if (expected.total()!=50000 || expected.rows().size()!=20) throw new AssertionError();
                long[][] ns=new long[2][40];
                for(int i=-6;i<40;i++) for(int j=0;j<2;j++){
                    int variant=(i+j)&1;
                    long t=System.nanoTime();
                    var actual=variant==0?baseline(url,page):records.page(2,false,page);
                    long elapsed=System.nanoTime()-t;
                    if(!actual.equals(expected))throw new AssertionError("page "+page+" content changed");
                    if(i>=0)ns[variant][i]=elapsed;
                }
                for(int k=0;k<2;k++){
                    Arrays.sort(ns[k]);
                    System.out.printf(Locale.ROOT,"page=%d method=%s p50=%.3f ms p95=%.3f ms%n",
                        page,k==0?"window":"index",ns[k][19]/1e6,ns[k][37]/1e6);
                }
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }
}

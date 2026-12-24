package kr.pungryu;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/** One personal best per species. No room keys, account IDs or guest identifiers leave the database. */
final class CatchRecords {
    private final String url;
    static final int PAGE_SIZE = 20;
    record Species(int fish, String name, double cm, int anglers, long catches) {}
    record Row(long rank, String name, double cm, long count, int area, long caughtAt) {}
    record CastRow(long rank, String name, double metres, long count, int area, long caughtAt) {}
    record CastPage(List<CastRow> rows, long total) {}
    record Page(List<Row> rows, long total) {}
    record News(long id,String kind,int category,String name,int score,int rank,boolean tied) {}

    CatchRecords(String url) throws SQLException {
        this.url = url;
        try (var db=DriverManager.getConnection(url);var st=db.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("""
                CREATE TABLE IF NOT EXISTS angler_best (
                  fish INTEGER NOT NULL, owner TEXT NOT NULL, nickname TEXT NOT NULL,
                  mm INTEGER NOT NULL, amount INTEGER NOT NULL, area INTEGER NOT NULL, caught INTEGER NOT NULL,
                  PRIMARY KEY (fish,owner)
                )""");
            st.execute("CREATE INDEX IF NOT EXISTS longest_fish ON angler_best(fish,mm DESC,caught)");
            st.execute("""
                CREATE TABLE IF NOT EXISTS cast_best (
                  surf INTEGER NOT NULL, owner TEXT NOT NULL, nickname TEXT NOT NULL,
                  dm INTEGER NOT NULL, amount INTEGER NOT NULL, area INTEGER NOT NULL, caught INTEGER NOT NULL,
                  PRIMARY KEY (surf,owner)
                )""");
            st.execute("CREATE INDEX IF NOT EXISTS longest_cast ON cast_best(surf,dm DESC,caught)");
            st.execute("CREATE INDEX IF NOT EXISTS most_fish ON angler_best(fish,amount DESC,mm DESC,caught)");
            // Both slots use this ledger. Triggers also cover a guest cast
            // from a draining slot, and roll back with a rejected catch.
            st.execute("""
                CREATE TABLE IF NOT EXISTS ranking_news (
                  id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, category INTEGER NOT NULL,
                  nickname TEXT NOT NULL, score INTEGER NOT NULL, place INTEGER NOT NULL, tied INTEGER NOT NULL
                )""");
            st.execute("""
                CREATE TRIGGER IF NOT EXISTS trim_ranking_news AFTER INSERT ON ranking_news BEGIN
                  DELETE FROM ranking_news WHERE id<=NEW.id-256;
                END""");
            for(boolean update:new boolean[]{false,true}){
                bulletin(st,"fish","angler_best","fish","mm",update);
                bulletin(st,"cast","cast_best","surf","dm",update);
            }
            bulletin(st,"count","angler_best","fish","amount",true);
        }
    }

    // Match the first page's RANK() including ties. Bounded index scans
    // avoid counting the entire table on every cast. Count notices are for
    // overtaking or catching an angler, not every catch by the same leader.
    private static void bulletin(Statement st,String kind,String table,String group,String score,boolean update)
            throws SQLException {
        String changed=update?"NEW."+score+">OLD."+score:"1";
        if(kind.equals("count"))changed+="""
             AND EXISTS(SELECT 1 FROM angler_best WHERE fish=NEW.fish
               AND amount BETWEEN OLD.amount AND NEW.amount AND owner<>NEW.owner)
            """;
        st.execute("""
            CREATE TRIGGER IF NOT EXISTS news_%1$s_%2$s AFTER %2$s ON %3$s
            WHEN %6$s BEGIN
              INSERT INTO ranking_news(kind,category,nickname,score,place,tied)
                SELECT '%1$s',NEW.%4$s,NEW.nickname,NEW.%5$s,COUNT(*)+1,
                       EXISTS(SELECT 1 FROM %3$s WHERE %4$s=NEW.%4$s AND %5$s=NEW.%5$s AND owner<>NEW.owner)
                FROM (SELECT 1 FROM %3$s WHERE %4$s=NEW.%4$s AND %5$s>NEW.%5$s LIMIT %7$d)
                HAVING COUNT(*)<%7$d;
            END""".formatted(kind,update?"UPDATE":"INSERT",table,group,score,changed,PAGE_SIZE));
    }

    List<News> news(long after) throws SQLException {
        try(var db=DriverManager.getConnection(url);
            var st=db.prepareStatement("SELECT id,kind,category,nickname,score,place,tied FROM ranking_news WHERE id>? ORDER BY id")){
            st.setLong(1,after);
            var rows=new ArrayList<News>();
            try(var r=st.executeQuery()){
                while(r.next())rows.add(new News(r.getLong(1),r.getString(2),r.getInt(3),r.getString(4),
                        r.getInt(5),r.getInt(6),r.getBoolean(7)));
            }
            return rows;
        }
    }

    long lastNews() throws SQLException {
        try(var db=DriverManager.getConnection(url);var st=db.createStatement();
            var rows=st.executeQuery("SELECT COALESCE(MAX(id),0) FROM ranking_news")){
            rows.next();return rows.getLong(1);
        }
    }

    void add(String owner,String name,int fish,double cm,int area) throws SQLException {
        // Only called for a validated non-practice landing. A single UPSERT serializes both release slots.
        try (var db=DriverManager.getConnection(url)){ add(db,owner,name,fish,cm,area); }
    }

    static void add(Connection db,String owner,String name,int fish,double cm,int area) throws SQLException {
        try (var statement=db.prepareStatement("""
            INSERT INTO angler_best(fish,owner,nickname,mm,amount,area,caught) VALUES(?,?,?,?,1,?,?)
            ON CONFLICT (fish,owner) DO UPDATE SET
              amount=amount+1,
              nickname=CASE WHEN excluded.mm>mm THEN excluded.nickname ELSE nickname END,
              area=CASE WHEN excluded.mm>mm THEN excluded.area ELSE area END,
              caught=CASE WHEN excluded.mm>mm THEN excluded.caught ELSE caught END,
              mm=MAX(mm,excluded.mm)
            """)) {
            statement.setInt(1,fish);statement.setString(2,owner);statement.setString(3,name);
            statement.setInt(4,Math.toIntExact(Math.round(cm*10)));statement.setInt(5,area);
            statement.setLong(6,System.currentTimeMillis());
            statement.executeUpdate();
        }
    }

    void splash(String owner,String name,boolean surf,double metres,int area) throws SQLException {
        try(var db=DriverManager.getConnection(url);var st=db.prepareStatement("""
            INSERT INTO cast_best(surf,owner,nickname,dm,amount,area,caught) VALUES(?,?,?,?,1,?,?)
            ON CONFLICT (surf,owner) DO UPDATE SET
              amount=amount+1,
              nickname=CASE WHEN excluded.dm>dm THEN excluded.nickname ELSE nickname END,
              area=CASE WHEN excluded.dm>dm THEN excluded.area ELSE area END,
              caught=CASE WHEN excluded.dm>dm THEN excluded.caught ELSE caught END,
              dm=MAX(dm,excluded.dm)
            """)){
            st.setBoolean(1,surf);st.setString(2,owner);st.setString(3,name);
            st.setInt(4,Math.toIntExact(Math.round(metres*10)));st.setInt(5,area);
            st.setLong(6,System.currentTimeMillis());
            st.executeUpdate();
        }
    }

    // The index supplies a deterministic page. Only the first tie group
    // can have members before the offset. Count strictly higher scores once
    // in that case, inside the same read snapshot as the total and the rows.
    private static final class PageRank {
        private final long offset;
        private long previous, rank, seen;
        PageRank(int page) { offset = (long) page * PAGE_SIZE; }
        long next(Connection db, String countHigher, int category, long score) throws SQLException {
            if (seen == 0 && offset > 0) {
                try (var query = db.prepareStatement(countHigher)) {
                    query.setInt(1, category);
                    query.setLong(2, score);
                    try (var r = query.executeQuery()) {
                        r.next();
                        rank = 1 + r.getLong(1);
                    }
                }
            } else if (seen == 0 || previous != score) {
                rank = offset + seen + 1;
            }
            previous = score;
            seen++;
            return rank;
        }
    }

    CastPage casts(boolean surf,int page) throws SQLException {
        var rows=new ArrayList<CastRow>();
        try(var db=DriverManager.getConnection(url)){
            db.setAutoCommit(false);
            long total;
            try(var count=db.prepareStatement("SELECT COUNT(*) FROM cast_best WHERE surf=?")){
                count.setBoolean(1,surf);
                try(var rs=count.executeQuery()){rs.next();total=rs.getLong(1);}
            }
            var ranks=new PageRank(page);
            try(var st=db.prepareStatement("""
                SELECT nickname,dm,amount,area,caught
                FROM cast_best WHERE surf=? ORDER BY dm DESC,caught,rowid LIMIT ? OFFSET ?
                """)){
                st.setBoolean(1,surf);st.setInt(2,PAGE_SIZE);st.setLong(3,(long)page*PAGE_SIZE);
                try(var rs=st.executeQuery()){
                    while(rs.next()){
                        long score=rs.getLong(2);
                        long rank=ranks.next(db,"SELECT COUNT(*) FROM cast_best WHERE surf=? AND dm>?",surf?1:0,score);
                        rows.add(new CastRow(rank,rs.getString(1),score/10.0,rs.getLong(3),rs.getInt(4),rs.getLong(5)));
                    }
                }
            }
            db.commit();
            return new CastPage(rows,total);
        }
    }

    List<Species> summary() throws SQLException {
        try(var db=DriverManager.getConnection(url);var st=db.createStatement();
            var result=st.executeQuery("""
                SELECT a.fish,b.nickname,b.mm,a.anglers,a.catches FROM
                  (SELECT fish,COUNT(*) anglers,SUM(amount) catches FROM angler_best GROUP BY fish) a
                JOIN angler_best b ON b.rowid=(
                  SELECT rowid FROM angler_best WHERE fish=a.fish ORDER BY mm DESC,caught,rowid LIMIT 1)
                ORDER BY b.mm DESC,a.fish
                """)) {
            var list=new ArrayList<Species>();
            while (result.next()) list.add(new Species(result.getInt(1),result.getString(2),
                result.getInt(3)/10.0,result.getInt(4),result.getLong(5)));
            return list;
        }
    }

    Page page(int fish,boolean counts,int page) throws SQLException {
        var rows=new ArrayList<Row>();
        // Both sort expressions are constants. Ties share a rank, even across pages.
        String field=counts?"amount":"mm";
        String order=counts?"amount DESC,mm DESC,caught,rowid":"mm DESC,caught,rowid";
        try(var db=DriverManager.getConnection(url)) {
            db.setAutoCommit(false);
            long total;
            try(var count=db.prepareStatement("SELECT COUNT(*) FROM angler_best WHERE fish=?")){
                count.setInt(1,fish);
                try(var result=count.executeQuery()){result.next();total=result.getLong(1);}
            }
            var ranks=new PageRank(page);
            String higher="SELECT COUNT(*) FROM angler_best WHERE fish=? AND "+field+">?";
            try(var statement=db.prepareStatement("SELECT nickname,mm,amount,area,caught FROM angler_best WHERE fish=? ORDER BY "+
                    order+" LIMIT ? OFFSET ?")){
                statement.setInt(1,fish);statement.setInt(2,PAGE_SIZE);statement.setLong(3,(long)page*PAGE_SIZE);
                try(var result=statement.executeQuery()){
                    while(result.next()){
                        long rank=ranks.next(db,higher,fish,result.getLong(counts?3:2));
                        rows.add(new Row(rank,result.getString(1),result.getInt(2)/10.0,
                                result.getLong(3),result.getInt(4),result.getLong(5)));
                    }
                }
            }
            db.commit();
            return new Page(rows,total);
        }
    }
}

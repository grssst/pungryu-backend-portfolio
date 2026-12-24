package kr.pungryu;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RankBoundaryTest {
    @TempDir Path dir;
    @Test void resultsMatchWindowRankAcrossMultiplePagesAndTies() throws Exception {
        var url="jdbc:sqlite:"+dir.resolve("ties.db");
        var records=new CatchRecords(url);
        try(var db=DriverManager.getConnection(url); var st=db.createStatement()){
            st.execute("""
                WITH RECURSIVE gen(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM gen WHERE i<173)
                INSERT INTO angler_best SELECT 2,'id'||i,'name'||i,200+i%7,1+i%3,7,i/5 FROM gen
                """);
            st.execute("INSERT INTO cast_best SELECT 1,owner,nickname,mm,amount,area,caught FROM angler_best");
            st.execute("INSERT INTO cast_best SELECT 0,owner,nickname,mm+1,amount,area,caught FROM angler_best");
            st.execute("INSERT INTO angler_best SELECT 3,owner,nickname,mm+1,amount,area,caught FROM angler_best");
            for (boolean counts:new boolean[]{true,false}){
                var expected=new ArrayList<String>();
                String field=counts?"amount":"mm";
                String order=counts?"amount DESC,mm DESC":"mm DESC";
                try(var r=st.executeQuery("SELECT RANK() OVER (ORDER BY "+field+" DESC),nickname "+
                        "FROM angler_best WHERE fish=2 ORDER BY "+order+",caught,rowid")){
                    while(r.next())expected.add(r.getLong(1)+"/"+r.getString(2));
                }
                var actual=new ArrayList<String>();
                var casts=new ArrayList<String>();
                for(int page=0;page<10;page++){
                    var result=records.page(2,counts,page);
                    assertEquals(173,result.total());
                    result.rows().forEach(row->actual.add(row.rank()+"/"+row.name()));
                    if(!counts)records.casts(true,page).rows().forEach(row->casts.add(row.rank()+"/"+row.name()));
                }
                assertEquals(expected,actual);
                if(!counts)assertEquals(expected,casts);
            }
            assertEquals(0,records.page(2,true,Integer.MAX_VALUE).rows().size());
        }
    }
}

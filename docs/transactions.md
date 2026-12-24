# 재전송된 주문을 어디까지 같은 거래로 볼까

구매 단위는 게임 안에서 얻는 냥이다. 사용자가 동일한 요청을 여러 번 전송하거나 이전 서버와 새 서버에 동시에 주문하더라도 한 번만 차감해야 한다. 아래는 비공개 서버에서 발췌한 구현과 테스트다. 이 파일에 나온 코드는 원본의 일부이며, 공개 저장소에서 독립 실행되는 부분은 랭킹 모듈이다.

## 1. 구매자와 금액은 서버에서 결정한다

로그인 세션과 CSRF 토큰으로 요청자를 확인한다. 클라이언트가 보내는 가격은 화면에 표시한 견적이다. 서버 가격과 다르면 주문을 거절한다.

```java
    @PostMapping("/gear")
    Map<String,Object> buy(@RequestBody Order order, HttpServletRequest request) {
        var member = requireMember(request);
        if(order.watched()!=0||order.orderId()==null||order.price()<=0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return ledger.buy(member.id(),new Ledger.Gear(order.kind(),order.item()),order.orderId(),order.price());
    }
```

## 2. 영수증과 지갑을 같은 트랜잭션에 둔다

장비는 중복 소유할 수 없다. 같은 주문을 다시 처리할 때 이미 소유한 장비라면 변경을 취소한다. 주문번호를 다른 상품에 재사용한 경우에는 충돌로 처리한다. 같은 주문번호를 다른 계정이 쓰는 경우는 독립적이다. 영수증의 기본 키는 `(number, owner)`다.

```java
    Map<String,Object> buy(UUID id,Gear g,String orderId,long quote){
        if(!valid(g)||!validKey(orderId))throw conflict();
        long price=prices.get(g.kind)[g.item-1];
        if(price!=quote)throw conflict();
        return change(List.of(id),(a,db)->{
            Wallet w=a.getFirst();
            if(w==null)throw conflict();
            // Even if the gear is already owned, a different order may not
            // reuse a settled key. Identical retries leave the revision alone.
            if(!HarborLog.compatibleOrder(db,id,orderId,g,price))throw conflict();
            boolean created=w.gear.add(g);
            if(created){
                // The receipt and debit commit together. The same order cannot
                // be debited twice across game versions.
                HarborLog.receipt(db,orderId,id,"장터","구매",g.kind,g.item,0,1,-price,null);
                w.debit(price);
            }
            return Map.<String,Object>of("created",created,"wallet",w);
        },result->Boolean.TRUE.equals(result.get("created")));
    }
```


```java
    static boolean compatibleOrder(Connection db, UUID owner, String key, Ledger.Gear gear, long price) throws SQLException {
        try(var query=db.prepareStatement("""
            SELECT action,kind,item,coins FROM receipts WHERE number=? AND owner=?
            """)){
            query.setString(1,key);
            query.setString(2,owner.toString());
            try(var r=query.executeQuery()){
                return !r.next() || ("구매".equals(r.getString(1)) && gear.kind().equals(r.getString(2))
                    && gear.item()==r.getInt(3) && -price==r.getLong(4));
            }
        }
    }
    static void receipt(Connection db,String number,UUID owner,String peer,String action,String kind,
                        int item,double cm,long quantity,long coins,String tag)throws SQLException{
        try(var p=db.prepareStatement("INSERT OR IGNORE INTO receipts VALUES(?,?,?,?,?,?,?,?,?,?,?)")){
            p.setString(1,number);p.setString(2,owner.toString());p.setLong(3,System.currentTimeMillis());
            p.setString(4,peer);p.setString(5,action);p.setString(6,kind);p.setInt(7,item);
            p.setDouble(8,cm);p.setLong(9,quantity);p.setLong(10,coins);p.setString(11,tag);
            if(p.executeUpdate()!=1)throw Ledger.conflict();
        }
    }
```

### 쓰기 경계

같은 JVM의 `synchronized`는 다른 배포 슬롯을 잠그지 못한다. 두 프로세스가 같은 로컬 볼륨에 있는 SQLite 파일을 열기 때문에 읽기 전에 `BEGIN IMMEDIATE`로 쓰기 권한을 얻는다. 잔액 부족이나 영수증 충돌이 발생하면 함께 롤백한다. 이 방식은 지갑 쓰기가 직렬화되는 제약이 있다.

```java
    // IMMEDIATE takes the writer lock before reading the account.
    private interface Write<T>{T apply(List<Wallet> wallets,Connection db)throws SQLException;}
    private <T> T change(List<UUID> ids,Write<T> fn){
        return change(ids,fn,result->true);
    }
    private synchronized <T> T change(List<UUID> ids,Write<T> fn,java.util.function.Predicate<T> modified){
        try(var db=DriverManager.getConnection(url);var st=db.createStatement()){
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("BEGIN IMMEDIATE");
            try(var read=db.prepareStatement("SELECT data FROM wallet WHERE owner=?");
                var save=db.prepareStatement("INSERT OR REPLACE INTO wallet(owner,data) VALUES(?,?)")){
                var accounts=new ArrayList<Wallet>();
                for(UUID id:ids){
                    read.setString(1,id.toString());
                    try(var row=read.executeQuery()){
                        accounts.add(row.next()?json.readValue(row.getString(1),Wallet.class):null);
                    }
                }
                T result=fn.apply(accounts,db);
                if(!modified.test(result)){
                    st.execute("ROLLBACK");
                    return result;
                }
                for(int i=0;i<ids.size();i++){
                    var w=accounts.get(i);
                    if(w==null)throw conflict();
                    w.revision++;
                    save.setString(1,ids.get(i).toString());
                    save.setString(2,json.writeValueAsString(w));
                    save.executeUpdate();
                }
                st.execute("COMMIT");
                return result;
            } catch(Exception ex){ st.execute("ROLLBACK");throw ex; }
        } catch(SQLException|IOException ex){failedSaves.increment();throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"ledger",ex);}
    }
```

## 3. 경쟁 상황과 실패 후 상태를 검증한다

두 Ledger 인스턴스가 임시 파일 하나를 공유한다. 8개 요청을 동시에 출발시켜 장비 지급, 차감, 영수증이 하나씩인지 확인했다. 1,500냥에서 950냥을 사용한 뒤 550냥이 남는다. 이후 요청 실패와 재시도 때 지갑 버전까지 검증한다. 단일 JVM 안에서 두 인스턴스를 사용한 테스트이므로 실제 운영 중 두 서버에 동일한 요청을 보낸 실험과는 구분한다.

| 상황 | 확인한 결과 |
|---|---|
| 950냥짜리 장비에 1냥을 전송 | 가격 불일치로 거절, 잔액 1,500냥 유지 |
| 8개 스레드에서 같은 구매 요청 후 재전송 | 지급 1건, 영수증 1장, 재전송 결과 `created=false` |
| 잔액 부족으로 차감 실패 | 영수증과 소유권이 남지 않고 지갑 버전 유지 |
| 같은 계정으로 주문 키를 다른 상품에 재사용 | 충돌 처리, 추가 차감 없음 |
| 두 계정이 같은 키로 미끼를 4회씩 요청 | 계정마다 11냥씩 한 번 차감, 각자 미끼 45개와 영수증 1장 |

장비는 하나만 가질 수 있고 미끼는 반복 구매할 수 있다. 장비 재시도는 기존 소유 여부를 응답에 담는다. 미끼는 중복 요청을 409로 거절한다. 두 경우 모두 지갑의 최종 상태가 한 번만 변했는지를 검증한다.

```java
    @Test void simultaneousOrdersAcrossSlotsAndReplay() throws Exception{
        var next=anotherSlot();
        setGold(1500);
        var line=new Ledger.Gear("line",4);
        String key=UUID.randomUUID().toString();
        assertThatThrownBy(()->store.buy(a,line,key,1)).isInstanceOf(ResponseStatusException.class);
        assertThat(store.read(a).gold).isEqualTo(1500);
        var gate=new java.util.concurrent.CyclicBarrier(8);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(8)){
            var orders=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for(int i=0;i<8;i++){
                var db=i%2==0?store:next;
                orders.add(pool.submit(()->{gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return Boolean.TRUE.equals(db.buy(a,line,key,950).get("created"));}));
            }
            int created=0;
            for(var order:orders)if(order.get(10,java.util.concurrent.TimeUnit.SECONDS))created++;
            assertThat(created).isOne();
        }
        assertThat(store.read(a).gold).isEqualTo(550);
        assertThat(store.log.receipts(a,0)).filteredOn(r->r.number().equals(key)).hasSize(1);
        assertThat(next.buy(a,line,key,950).get("created")).isEqualTo(false);
        assertThat(store.read(a).gold).isEqualTo(550);
        assertThat(store.read(a).gear).contains(line);
        assertThat(store.read(b).gear).doesNotContain(line);
    }
    @Test void rejectedDebitAndReplaysDoNotAdvanceTheWalletOrLeakReceipts() throws Exception {
        var next=anotherSlot();
        var line=new Ledger.Gear("line",4);
        var key=UUID.randomUUID().toString();
        long initial=store.read(a).revision;
        assertThatThrownBy(()->store.buy(a,line,key,950)).isInstanceOf(ResponseStatusException.class);
        assertThat(next.read(a).revision).isEqualTo(initial);
        assertThat(next.read(a).gear).doesNotContain(line);
        assertThat(next.log.receipts(a,0)).isEmpty();
        setGold(1200);
        store.buy(a,line,key,950);
        assertThat(next.buy(a,line,key,950).get("created")).isEqualTo(false);
        assertThatThrownBy(()->next.buy(a,new Ledger.Gear("boat",1),key,60000))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(store.read(a).revision).isEqualTo(initial+1);
        assertThat(store.read(a).gold).isEqualTo(250);
        assertThat(next.log.receipts(a,0)).hasSize(1);
    }
```

## 4. 반복 구매 가능한 미끼

장비와 달리 미끼는 한 번 구매한 뒤 다시 살 수 있다. 계정이 둘이면 영수증도 계정별로 하나씩 생성돼야 한다. 중복 미끼 주문은 409로 거절한다. 장비의 중복 요청은 현재 지갑과 `created=false`를 돌려준다. 두 API는 중복 차감을 막지만 응답 규약은 다르다.

```java
    @Test void concurrentBaitOrdersSettleOncePerBuyer() throws Exception{
        var next=anotherSlot();
        String key=UUID.randomUUID().toString();
        var order=json.createObjectNode().put("action","bait").put("tag",key).put("slot",1).put("price",10);
        assertThatThrownBy(()->store.play(a,order)).isInstanceOf(ResponseStatusException.class);
        order.put("price",11);
        var gate=new java.util.concurrent.CyclicBarrier(8);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(8)){
            var requests=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for(int i=0;i<8;i++){
                var db=i%2==0?store:next;
                UUID buyer=i>=4?b:a;
                requests.add(pool.submit(()->{
                    gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    try{
                        db.play(buyer,order);
                        return true;
                    }catch(ResponseStatusException ex){
                        assertThat(ex.getStatusCode().value()).isEqualTo(409);return false;
                    }
                }));
            }
            int settled=0;
            for(var r:requests)if(r.get(10,java.util.concurrent.TimeUnit.SECONDS))settled++;
            assertThat(settled).isEqualTo(2);
        }
        assertThat(store.read(a).gold).isEqualTo(489);
        assertThat(store.read(b).gold).isEqualTo(489);
        assertThat(store.read(a).baitStock[1]).isEqualTo(45);
        assertThat(store.log.receipts(a,0)).hasSize(1);
        assertThat(store.log.receipts(b,0)).hasSize(1);
    }
```

## 실결제로 확장할 때 남는 과제

현재 범위는 게임 내 재화다. PG 승인 요청, 외부 결제사 웹훅, 취소·부분 환불, 정산 대사는 구현 범위 밖이다. 외부 승인이 개입하면 하나의 로컬 트랜잭션으로 원자성을 보장할 수 없다. 주문 상태 전이, 외부 거래 ID별 중복 처리 방지, 타임아웃 후 승인 재조회, 지급 실패 보상 및 대사 절차를 추가해야 한다.
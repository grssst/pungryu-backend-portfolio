# 방 하나에서 느린 연결을 격리하기

입장 처리와 상태 전달은 수명과 실패 조건이 다르다. 방 입장에서는 서로 다른 두 사람이 같은 자리를 얻으면 안 된다. 이미 지난 위치 정보는 다음 전송 주기에 최신값으로 대체할 수 있다.

## 인원 분산

현재 공개 채널은 목표 인원 16명, 정원 24명이다. 기본 설정에서 공개 채널은 최대 4개다. 빈 채널을 정리한 뒤 같은 맵에서 기존 채널 복귀를 먼저 시도한다. 복귀하지 못하면 인원이 적은 채널부터 검토하고, 가장 한산한 곳도 목표 인원에 도달하면 한도 안에서 채널을 추가한다. 초대 방은 정원 8명이다. 서비스 용량에 대한 부하 테스트 수치와 구분해야 한다. 아래는 입장 처리의 일부다.

```java
    // No invitation indexes a public room. Discard vacated rooms and their logs.
    synchronized Entry enterPublic(String name,FishingRoom.Pose pose){return enterPublic(name,pose,"");}
    synchronized Entry enterPublic(String name, FishingRoom.Pose pose,String preferred) {
        publicParties.removeIf(p -> p.room().empty());
        if(pose==null || pose.area()!=FishingRoom.BAY_AREA && pose.area()!=FishingRoom.BEACH)return denied("pose");
        int area=pose.area();
        var channels=publicParties.stream().filter(p->p.room().publicArea()==area)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        for(var party:channels){
            if(!party.title().equals(preferred)||party.room().size()>=party.room().capacity())continue;
            var r=party.room().join(name,pose);
            if(r.error()==null)return new Entry("",party,r.id(),area,null);
        }
        // Capture counts once. Departures use room locks and can race admission.
        var load = new HashMap<Party, Integer>();
        for (var p : channels) load.put(p, p.room().size());
        channels.sort(Comparator.comparingInt(load::get));
        boolean expand = publicParties.size() < channelLimit
                && (channels.isEmpty() || load.get(channels.getFirst()) >= target);
        if (!expand) {
            boolean taken = false;
            for (var party : channels) {
                var result = party.room().join(name, pose);
                if (result.error() == null) return new Entry("", party, result.id(), area, null);
                if ("taken".equals(result.error())) taken = true;
                else if (!"full".equals(result.error())) return denied(result.error());
            }
            return denied(taken ? "taken" : "full");
        }
```

## 전송 중인 클라이언트에는 이전 위치를 쌓지 않는다

한 주기 안에서 방별로 스냅샷을 한 번 만들고 같은 JSON 메시지를 재사용한다. 전송 중인 연결은 다음 주기로 넘기고 가상 스레드에서 전송한다. 알림과 대화는 위치와 분리한 유한 큐에 보관한다. 다음은 해당 경로의 일부다.

```java
    @Scheduled(fixedDelay = 50)
    void broadcast() throws JsonProcessingException {
        if (peers.isEmpty()) return;
        long now = System.nanoTime();
        var snapshots = new java.util.HashMap<FishingRoom, FishingRoom.Snapshot>();
        var packets = new java.util.HashMap<FishingRoom, TextMessage>();
        for (var peer : peers.values()) {
            if (now - peer.seen > (peer.player == 0 ? 8 : 65) * SECOND) {
                stop(peer, 4008, "timeout");
                continue;
            }
            if (peer.player == 0) continue;
            var state = snapshots.computeIfAbsent(peer.room, FishingRoom::snapshot);
            boolean changed = peer.delivered != state.revision();
            if ((!changed && peer.speech.isEmpty() && peer.notices.isEmpty() && peer.skies.isEmpty()) || !peer.sending.compareAndSet(false, true)) continue;
            if (changed && !packets.containsKey(peer.room)) {
                packets.put(peer.room, new TextMessage(json.writeValueAsString(state)));
            }
            TextMessage frame = changed ? packets.get(peer.room) : null;
            Thread.startVirtualThread(() -> {
                try {
                    if (frame != null) {
                        peer.session.sendMessage(frame);
                        peer.delivered = state.revision();
                    }
```

## 경계

50ms는 예약 지연값이다. 전송률이나 FPS를 보장하지 않는다. 방 상태는 서버 메모리에 남기 때문에 배포 중 기존 소켓과 초대 링크는 같은 서버를 향하도록 유지한다. 동시 접속이 커지면 먼저 전송 지연, 큐 깊이, 지갑 쓰기 대기와 GC 시간을 계측해야 한다.
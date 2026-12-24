# 20명만 보여줄 때 5만 명의 순위가 필요한가

### 측정한 경로

한 어종에 대한 조회에서 참가자 수와 개인 최고 기록을 반환한다. 체장 동점은 같은 순위다. 표시 순서는 기록 시간과 행 번호까지 비교해 결정한다. 기존 쿼리에서 `LIMIT`은 윈도 함수 평가와 최종 정렬 뒤에 적용된다.

```sql
SELECT RANK() OVER (ORDER BY mm DESC), nickname, mm, amount, area, caught
FROM angler_best WHERE fish=?
ORDER BY mm DESC, caught, rowid
LIMIT 20 OFFSET ?;
```

정렬에 동점을 풀기 위한 열을 추가해도 순위를 매기는 기준은 그대로 둬야 한다. 예를 들어 19·20·21번째 기록이 모두 51cm이면 두 번째 페이지의 첫 순위는 19위, 다음 새 기록은 22위다.

### 변경

1. 체장은 `(fish, mm DESC, caught)`, 마릿수는 `(fish, amount DESC, mm DESC, caught)`, 비거리는 `(surf, dm DESC, caught)` 인덱스 순서로 20행만 읽는다.
2. 첫 페이지는 1위로 시작한다. 이후 페이지에서는 첫 기록보다 점수가 엄격히 높은 행을 한 번 세고 1을 더한다. 앞 페이지에서 시작한 동점 그룹도 정확히 이어진다.
3. 다음 점수가 같으면 순위를 유지하고, 바뀌면 `offset + 현재 행의 페이지 내 순번`을 쓴다. 전체 인원, 결과 행, 첫 순위의 기준은 한 읽기 트랜잭션에서 조회한다.

### 실행 계획에서 사라진 작업

동일한 데이터베이스에서 두 쿼리 모두 `longest_fish` 인덱스를 탔다. 차이는 그다음에 있었다. SQLite 3.50.3에서 윈도 함수의 결과를 다시 읽고 표시 순서로 정렬하기 위해 임시 B-tree를 사용했다. 순위 산출과 화면에 표시할 20행을 읽는 작업을 분리하자 이 정렬 단계가 사라졌다.

```text
PLAN window
  CO-ROUTINE (subquery-2)
  SEARCH angler_best USING INDEX longest_fish (fish=?)
  SCAN (subquery-2)
  USE TEMP B-TREE FOR ORDER BY
PLAN page
  SEARCH angler_best USING INDEX longest_fish (fish=?)
PLAN higher
  SEARCH angler_best USING COVERING INDEX longest_fish (fish=? AND mm>?)
PLAN total
  SEARCH angler_best USING COVERING INDEX most_fish (fish=?)
```

`higher`는 다음 페이지 첫 행의 순위를 계산하는 범위 조회다. `total`은 두 방식에서 공통으로 사용한다. 둘 다 인덱스만으로 결과를 얻었다. `rankingBench`는 측정 전에 이 네 가지 실행 계획을 출력한다. 계획 출력에 사용하는 SQL은 설명을 위해 복사했고 측정 시에는 실제 구현인 `CatchRecords.page`를 호출한다.

### 로컬 비교

| 페이지 | 기존 p50 | 변경 p50 | 기존 p95 | 변경 p95 |
|---:|---:|---:|---:|---:|
| 1 | 180.294 ms | 4.942 ms | 191.345 ms | 5.768 ms |
| 250 | 172.185 ms | 5.069 ms | 181.622 ms | 6.061 ms |
| 2,500 | 180.971 ms | 7.135 ms | 192.136 ms | 8.317 ms |

Windows 11, Java 21.0.13, SQLite JDBC 3.50.3.0, WAL. 한 어종에 합성 기록 5만 건을 넣고 각 방식·페이지마다 6회 예열, 40회 측정했다. 매 회차 먼저 실행하는 방식을 번갈아 바꿨다. p50과 p95는 정렬된 40개 측정값 중 20번째와 38번째 값이다. 비교마다 행 데이터와 총인원이 같은지 확인한다.

연결 열기와 닫기, 인원수 쿼리, 결과 객체 생성까지 포함한다. HTTP, JSON 직렬화, 동시 쓰기 부하는 제외했다. 실제 사용자의 응답 시간과 구분해야 한다. 전체 참가자 수를 세고 깊은 페이지에서는 앞 행도 읽어야 하므로 조회 비용은 여전히 데이터 크기에 영향을 받는다.

### 별도 환경에서 재현한 결과

[GitHub Actions에서 첫 실행](https://github.com/grssst/pungryu-backend-portfolio/actions/runs/51567618282)도 같은 데이터 생성 규칙을 썼다. Linux 러너에서 첫 페이지의 p50은 **66.271 → 2.075 ms**, 마지막 페이지에서는 **78.357 → 4.721 ms**였다. 각 환경 안에서 두 방식을 비교했다. CI 통과 기준은 결과 일치다. 공유 러너의 가변적인 속도에 임의의 통과선을 두지 않았다.

[측정 코드](../bench/RankingBench.java) · [측정 로그](measurements.txt) · [동점 검증](../src/test/java/kr/pungryu/RankBoundaryTest.java)

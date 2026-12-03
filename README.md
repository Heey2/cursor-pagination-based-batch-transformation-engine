# 커서 페이징 기반 배치 변환 엔진

데이터 이관 중 여러 테이블에 흩어진 값을 새 암호화 정책에 맞춰 전환해야 했습니다. 테이블마다 PK와 대상 컬럼이 달랐고, 같은 행에서도 컬럼에 따라 적용할 정책이 달랐습니다. 작업을 다시 실행할 때는 이미 전환한 행을 건너뛸 수 있어야 했습니다.

제가 설계한 배치는 **테이블별 전환 규칙을 명세로 관리하고, 조회·변환·저장 흐름을 공유**합니다. 이 저장소는 그 흐름을 쇼핑몰 예제로 옮긴 Java/JDBC 코드입니다. 실제 암호화는 전환 후 길이가 늘어나는 합성 값으로 모의했습니다.

## 설계에서 결정한 것

| 상황 | 선택과 이유 | 확인할 코드 |
|---|---|---|
| 테이블마다 전환할 컬럼과 정책이 달랐습니다. | 테이블명, PK, 대상 컬럼, 적용 정책을 명세에 모았습니다. 기존 정책을 쓰는 컬럼이 추가될 때 조회·변환·저장 코드를 테이블마다 수정할 필요가 없기 때문입니다. | [MigrationSpecRegistry.java](src/example/batch/MigrationSpecRegistry.java) |
| 전체 데이터를 한 번에 메모리에 올리면 처리량에 따라 메모리 사용량이 커집니다. | 마지막으로 읽은 PK를 기준으로 다음 페이지를 조회합니다. 한 번에 메모리에 올리는 행 수를 제한하고, 뒤쪽 페이지를 읽을 때 큰 OFFSET으로 앞선 행을 다시 건너뛰는 비용을 피할 수 있습니다. | [MigrationEngine.java](src/example/batch/MigrationEngine.java) |
| 행마다 변환할 값이 다르고, DB 쓰기에는 트랜잭션이 필요했습니다. | 행 변환은 페이지 안에서 병렬로 처리합니다. NULL이나 빈 값은 건너뛰므로 행마다 갱신할 컬럼이 달라질 수 있습니다. 변환을 마친 뒤 같은 UPDATE 문끼리 JDBC 배치로 묶어 행마다 따로 쓰는 호출을 줄입니다. 쓰기 트랜잭션은 변환이 끝난 뒤 열고, 한 페이지 단위로 커밋합니다. | [ForwardProcessor.java](src/example/batch/ForwardProcessor.java) |

## 컬럼 하나를 추가하면 어디가 바뀌나

배송지의 전화번호에는 `CONTACT`, 주소에는 `ADDRESS`를 적용합니다. 같은 배치가 다섯 테이블을 아래 명세에 따라 처리합니다.

| 테이블 | PK | 연락처 정책 | 주소 정책 |
|---|---|---|---|
| `customer_contact` | `customer_id` | `phone_number`, `email` | |
| `shipping_destination` | `destination_id` | `recipient_phone` | `address_line1`, `address_line2` |
| `order_recipient` | `order_id` | `recipient_phone` | |
| `return_pickup` | `pickup_id` | `pickup_phone` | `pickup_address` |
| `billing_contact` | `billing_id` | `billing_email` | `billing_address` |

예를 들어 전환 작업을 시작하기 전에 반품 수거지의 상세 주소 컬럼도 전환하기로 했다면, 스키마에 있는 그 컬럼을 명세에 추가하면 됩니다.

```diff
 new TableMigrationSpec("return_pickup", "pickup_id", List.of(
-        contact("pickup_phone"), address("pickup_address")))
+        contact("pickup_phone"), address("pickup_address"), address("pickup_address_detail")))
```

엔진은 이 명세로 SELECT 컬럼과 조회 조건을 만들고, 변환기는 해당 컬럼에 주소 정책을 적용해 UPDATE에 포함합니다. 이미 지원하는 정책 중 어느 것을 적용할지 바꾸는 경우에도 수정 지점은 명세입니다. 새 처리 방식이 필요하면 [ColumnSpec.java](src/example/batch/ColumnSpec.java)에 구현합니다.

## 한 행이 실패하면 나머지는 어떻게 되나

100행 중 한 행의 입력 형식이 잘못됐다면, 그 행은 실패로 기록하고 나머지 99행은 계속 처리합니다. 입력 오류의 영향이 한 행에 그치므로 정상 행까지 재작업할 필요가 없습니다. DB에 쓰는 도중 제약 조건 오류가 나면 현재 페이지의 변경을 모두 되돌립니다. 앞 페이지에서 커밋한 결과는 유지됩니다.

**재실행 대상은 암호문 길이로 골랐습니다.** 업무 코드의 전환 쿼리는 대상 컬럼에 `컬럼 IS NOT NULL AND LENGTH(컬럼) <= ?`를 적용합니다. 임계값은 레거시 암호문의 최대 길이 설정에서 읽고, 기본값은 60바이트입니다. 기존 암호문과 전환 후 암호문이 이 기준으로 나뉜다는 전제에서, 별도 상태 컬럼 없이 미전환 행을 고를 수 있습니다.

[MigrationEngine.java](src/example/batch/MigrationEngine.java)도 같은 조건과 기본값을 사용합니다. 합성 값은 변환 후 60바이트를 넘도록 만들어 다음 조회에서 제외합니다. 빈 문자열은 길이 조건에 걸려 조회될 수 있고, 변환 단계에서 건너뜁니다.

같은 명세로 한 번에 하나의 배치를 실행하는 것을 전제로 했습니다. 한 행의 변환 결과는 하나의 UPDATE로 반영합니다. 재실행은 PK 처음부터 시작하되, 완료된 행을 건너뛰고 실패 원인을 해결한 행을 다시 처리할 수 있습니다.

전환을 마친 뒤 새 컬럼까지 대상으로 추가하면 한 행 안에 기존 길이와 전환 후 길이의 값이 섞일 수 있습니다. 현재 예제는 이 경우 해당 행을 실패로 분류합니다.

## 업무에서 전환을 되돌릴 때

업무 코드에서는 신규 형식의 암호문을 기준으로 복구 대상을 골라 레거시 형식으로 되돌렸습니다. 함께 갱신해야 하는 관련 레코드는 같은 트랜잭션에 묶었습니다. 이 저장소에서 실행할 수 있는 범위는 전환 경로입니다.

## 설계 확인

[MySQL 통합 테스트](test/example/batch/MigrationEngineMySqlTest.java)는 README에서 설명한 동작 세 가지를 확인합니다.

- 같은 배송지 행의 전화번호와 주소에 다른 정책을 적용합니다. PK가 연속되지 않는 데이터도 여러 페이지에 걸쳐 모두 처리하고, 재실행할 때 완료된 행을 건너뜁니다.
- 변환에 실패한 행이 있어도 같은 페이지의 정상 행은 저장합니다.
- 두 번째 페이지에서 DB 제약 조건을 위반하면 그 페이지의 변경을 되돌리고, 첫 번째 페이지의 커밋은 유지합니다.

실행에는 빈 MySQL 테스트 스키마와 Connector/J가 필요합니다. 실행 예시는 테스트 파일 상단에 적었습니다.

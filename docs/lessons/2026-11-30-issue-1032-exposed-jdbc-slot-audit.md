# Exposed JDBC virtual group의 slot audit identity 보존

## 맥락

`LeaderSlot`은 그룹 선거의 lock 이름과 요청별 `leaderId`를 함께 전달합니다. Exposed JDBC virtual-thread group은 반환 결과의 `LeaderRunResult.Elected.leaderId`는 보존했지만, action 실행 문맥의 `LeaderLockHandle.auditLeaderId`에는 이 값을 전달하지 않았습니다. 그 결과 `LockExtender` lease-extension observer가 같은 선거를 `null` identity로 관찰했습니다.

## 원인

virtual-thread wrapper의 slot overload가 `delegate.runIfLeader(slot.lockName, action)`을 호출해 slot identity를 버렸고, Exposed group elector의 공통 handle 생성 경로도 `auditLeaderId`를 지정하지 않았습니다. 결과 overload는 반환 객체에만 `leaderId`를 사후 주입했기 때문에 실행 문맥과 결과가 서로 다른 계약을 보였습니다.

## 결정

- lock-name 호출은 기존처럼 `auditLeaderId = null`로 유지합니다.
- `runIfLeader(LeaderSlot, ...)`와 `runIfLeaderResult(LeaderSlot, ...)`는 공통 실행 경로에 `slot.leaderId`를 전달합니다.
- virtual-thread wrapper는 두 slot overload를 delegate의 slot-aware 경로로 호출합니다.
- bridge 플래그만 바뀌는 Kotlin compiler descriptor 전환은 소유 클래스와 정확한 descriptor를 ABI 분류기에 등록하되, 다른 public member 변경은 계속 미분류로 남깁니다.

## 검증

- 회귀 테스트가 수정 전 `context.auditLeaderId == null`로 RED, 수정 후 H2/PostgreSQL/MySQL_V8에서 action/result 두 경로 모두 GREEN입니다.
- Exposed JDBC 전체 테스트 412건, facade 계약 37개 변환·consumer callsite 68개·self-test, Detekt, ABI gate를 통과했습니다.

## 향후 점검

새로운 group backend 또는 wrapper의 slot overload를 추가·변경할 때는 반환 result의 `leaderId`뿐 아니라 action 내부 `LockExtender`/lease observer context의 `auditLeaderId`도 같은 slot identity인지 확인합니다. lock-name overload의 기존 ABI와 compiler bridge descriptor를 변경하지 말고, 불가피한 bridge-only 전환은 owner와 전체 descriptor를 고정해 분류합니다.

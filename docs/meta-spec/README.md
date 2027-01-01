# beatoraja 메타 명세

상태: **제안. 채택된 항목은 없다.** 본체의 동작을 바꾸지 않는다.
기준: beatoraja dev `b385d711`. 코드와 문서를 읽어 정리했고, 게임은 실행하지 않았다.

beatoraja 안의 차이(판정 규칙, 컨트롤러 방식, 스킨 형식 등)를 하나씩 "어떻게 할까"로 다루지 않는다. **어떤 조건과 속성을 정의하면 그 차이들이 모두 적히는가**를 찾는다.

## 짜임

```text
docs/meta-spec/
  foundation/   무엇을 기준으로 나누나 (게임 연구의 모델, 문헌)
  method/       속성과 조건을 어떻게 찾고 적나
  beatoraja/    그 방법을 beatoraja에 적용한 결과
  verification.md   무엇을 어디까지 확인했나
```

| 묶음 | 문서 | 답하는 질문 |
|---|---|---|
| 기준 | [메타 범주](foundation/meta-categories.md) | 속성이 빠지거나 섞이지 않았는지 무엇으로 판단하나 |
| | [참고 문헌과 선례](foundation/references.md) | 무엇을 읽었고 어디까지 읽었나 |
| 방법 | [속성을 찾는 방법](method/attribute-discovery.md) | 속성을 어떻게 찾고 어떤 틀로 적나 |
| | [행동과 조건](method/action-conditions.md) | 경우마다 다른 값의 "경우"는 무엇으로 이루어지나 |
| 적용 | [분야별 규약](beatoraja/field-conventions.md) | 여섯 분야의 차이는 어떤 조건의 조합인가 |
| | [구동기 속성](beatoraja/engine-attributes.md) | 판정 규칙을 설명하려면 무엇이 필요한가 |
| | [본체 속성](beatoraja/host-attributes.md) | 설정, 화면, 자원, 바깥 연결을 설명하려면 무엇이 필요한가 |
| | [판정 규칙 비교표](beatoraja/rule-comparison.md) | 규칙마다 실제 값은 얼마인가 |
| | [구동기 합의안](beatoraja/engine-agreement.md) | 그 값을 어떻게 다루기로 할까 |
| | [묶음 도구와의 경계](beatoraja/package-tool-boundary.md) | 곡 묶음을 받고 갱신하는 도구와 어디서 만나나 |
| 확인 | [확인 기록](verification.md) | 근거, 어긋난 곳, 돌려 볼 사례, 모르는 것 |

## 읽는 순서

- **처음 읽는다면**: [분야별 규약](beatoraja/field-conventions.md) 1~2절. `pulsus` 하나로 전체 생각을 볼 수 있다.
- **새 규칙이나 기능을 넣는다면**: [구동기 합의안](beatoraja/engine-agreement.md)의 "새 규칙을 넣을 때 적을 것"과 해당 분야의 규약.
- **스킨을 만든다면**: [행동과 조건](method/action-conditions.md) 5절, [분야별 규약](beatoraja/field-conventions.md) 4절.
- **방법이 궁금하다면**: [메타 범주](foundation/meta-categories.md) → [속성을 찾는 방법](method/attribute-discovery.md) → [행동과 조건](method/action-conditions.md).

## 생각의 줄기

1. 바탕은 플레이어의 **행동**이다. 행동은 몸의 동작에서 시작해 게임의 작동을 거쳐 보고 듣는 것으로 돌아온다.
2. 차이를 견주어 **속성**을 찾는다.
3. 값이 경우마다 다르면 **조건**을 붙인다.
4. 이름 하나 안에서도 **부품**마다 조건과 출처가 다를 수 있으므로, 실제로 쓰인 **구성**을 남긴다.
5. 찾은 속성을 **메타 범주**에 놓아 빈칸을 찾고, 거기서 다시 2로 돌아간다.

## 주로 쓰는 말

| 말 | 뜻 |
|---|---|
| 동작 / 행동 | 몸이 하는 일 / 게임에서 뜻을 가진 일 |
| 속성 | 대상에 대한 질문 하나와 그 답의 형식 |
| 조건 | 어느 경우의 값인지를 가르는 질문 하나 |
| 행동 상황 | 조건이 모여 이루는, 행동이 일어나는 자리 (이름은 미정) |
| 부품 / 출처 | 따로 바뀔 수 있는 부분 / 그 부분이 누구의 것인가 |
| 고른 규칙 / 실제 구성 / 쓰인 매체 | 플레이어가 아는 것 / 실제로 도는 부품의 조합 / 그것이 일어난 바탕 |

## 속성 번호

| 번호 | 대상 | 문서 |
|---|---|---|
| R1~R19, P1~P6 | 판정 규칙의 판, 시도와 기록 | [구동기 속성](beatoraja/engine-attributes.md) |
| C, F, V, T, W, K, X | 설정, 저장 파일, 화면, 시도, 뒤에서 하는 일, 자원, 바깥 연결 | [본체 속성](beatoraja/host-attributes.md) |
| G1~G8, N1~N11 | 조건의 범주, 조건을 적을 때의 세부 속성 | [행동과 조건](method/action-conditions.md) |
| M1~M10 | 메타 범주의 빈칸에서 나온 후보 | [메타 범주](foundation/meta-categories.md) |

## 기존 문서와의 관계

- 이 폴더는 기존 `docs/`와 따로 둔다. 기존 문서는 고치지 않고 근거로만 가리킨다.
- 기존 문서나 코드 주석에서 어긋난 곳은 [확인 기록](verification.md) 2절에 모았다. 고칠지는 따로 정한다.

## 고칠 때

- 이 폴더를 더한 브랜치는 master `8223d817`에서 시작한다. 문서가 가리키는 코드와 `docs/` 파일은 dev `b385d711`의 것이라, 이 브랜치에는 없거나 위치가 다를 수 있다.
- 줄 번호는 기준 커밋의 것이다. 기준을 옮기면 [확인 기록](verification.md)부터 다시 맞춘다.
- 코드에서 읽은 것을 실행해 본 것처럼 적지 않는다.
- 필수 항목, 파일 형식, DB 구조는 여기서 정하지 않는다.

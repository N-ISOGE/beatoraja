# 확인 기록

[← 목차](README.md)

- 기준: beatoraja 0.9.0 `8223d81755b929438257edcc008d662747d85fbe` (모든 줄 번호)
- 처음에는 dev `b385d711`을 읽고 썼다. 그 근거를 0.9.0의 코드에서 다시 찾아 옮겼고, 0.9.0에 없는 동작은 빼거나 고쳤다.
- 한 일: 코드, 문서, 시험 파일 읽기와 숫자 계산. 대조는 모두 작성자가 직접 한 **자체 검토**다.
- 하지 않은 일: 게임 실행, 기존 시험 실행, 코드 수정

## 확인 수준

| 표시 | 뜻 |
|---|---|
| 코드 | 기준 커밋의 코드를 읽었다 |
| 시험 | 그 동작을 검사하는 시험 파일이 있고 내용을 읽었다. **시험을 돌리지는 않았다** |
| 문서 | 저장소 문서에 적힌 내용이다 |
| 미확인 | 알아내지 못했거나 실행이 필요하다 |

경로는 `P` = `src/bms/player/beatoraja/play/`, `T` = `test/bms/player/beatoraja/play/` 로 줄였다.

## 1. 핵심 주장

| # | 주장 | 근거 | 수준 |
|---|---|---|---|
| 1 | 고를 수 있는 규칙은 6개(lr2, pulsus, raindrop, bemuse, angolmois, beatoraja)이고 nanasi는 없다 | `P SecondaryScoringRule.java:5-10` | 코드 |
| 2 | nanasi 1552는 측정 대상이다. 판정 폭은 아직 모르고, 결과를 채점에 넣지 않았다 | `docs/nanasi-1552-measurement.md:27` | 문서, 시험 `T Nanasi1552ComparisonTest` |
| 3 | 규칙별 차이를 모은 문서는 저장소에 없다 | `docs/` 전체 이름 목록과 `Angolmois`·`Pulsus`·`判定方式` 검색. 관련 문서는 LR2 시험 README와 측정 문서뿐 | 문서 |
| 4 | beatoraja 7키 RANK 2의 BD는 늦은 210, 이른 165 | `P JudgeProperty.java:23, 250, 270-309` 식으로 계산 | 코드. 폭 시험은 `T KeyboardJudgeCompatibilityTest.java:235` |
| 5 | LR2는 RANK 4와 DEFEXRANK를 쓰지 않는다 | `P LunaticRave2Rules.java:17`, `P BMSPlayerRule.java:40-44` | 시험 `T LunaticRave2ComparisonTest.java:207-212, 245-259` |
| 6 | LR2는 한 입력의 BAD가 다음 노트로 이어진다 | `P LunaticRave2JudgeManager.java:291-295` | 시험 `T LunaticRave2LongNoteComparisonTest.java:117` |
| 7 | LR2는 풀콤보면 게이지 미달이어도 FULL COMBO | `P LunaticRave2JudgeManager.java:106-110` | 시험 `T SecondaryJudgingTest.java:64` |
| 8 | Angolmois는 위치로 재고 STOP 중에는 거리가 늘지 않는다 | `P AngolmoisEngine.java:105-120, 134-137, 206` | 코드. STOP이 든 C 대조 시험은 있으나(`T AngolmoisComparisonTest.java:81-85`) "STOP 중 늦게 누르기"를 따로 보지는 않는다 |
| 9 | Angolmois 판정·점수·게이지는 추출한 C 코드와 프레임마다 비교된다 | `T AngolmoisComparisonTest.java:180-208` | 시험 |
| 10 | Pulsus HARD는 0이 되어도 끝나지 않고 회복한다 | `P PulsusGrooveGauge.java:90-93` | 시험 `T PulsusComparisonTest.java:194, 238-250` |
| 11 | Pulsus LN은 점수에서 2개, 게이지에서 1개 | `P JudgeManager.java:73-82`, `P PulsusGrooveGauge.java:45-61` | 시험 `T PulsusComparisonTest.java:132-134, 164-169` |
| 12 | 보조 Pulsus는 7키 밖에서 다른 계산을 한다 | `P SecondaryJudging.java:80-86` | 코드. 7키 밖 시험은 찾지 못함 |
| 13 | HCN은 200 ms를 넘을 때마다, 갱신 한 번에 최대 한 번 | `P JudgeManager.java:266-284` | 코드 |
| 14 | 주 규칙은 시작 전에 확정되고 대체 이유가 남는다 | `P PrimaryScoringSelection.java:10-11, 62-105` | 시험 `T PrimaryScoringTest.java:77-83` |
| 15 | 옛 리플레이와 판 번호가 다른 리플레이는 beatoraja로 재생 | `P PrimaryScoringSelection.java:35-40` | 시험 `T PrimaryScoringTest.java:105-112` |
| 16 | IR에는 beatoraja 결과만 보낸다 | `result/MusicResult.java:329, 347-364` | 코드 |
| 17 | 점수 DB에는 규칙 판 번호가 없다 | `src`와 `test`에서 `ruleversion`, `rule_version`, `engineversion` 검색. 리플레이에서만 나옴. 최고 기록 표의 열 정의도 모두 읽음(`ScoreDatabaseAccessor.java:67-95`) | 코드 |
| 18 | 0.9.0과 dev `b385d711`의 판정 폭·게이지 숫자·노트 선택이 같다 | 두 판의 JudgeProperty, GaugeProperty, GrooveGauge, JudgeManager, LunaticRave2Rules·JudgeManager, AngolmoisEngine·Chart, PulsusNoteRules·GrooveGauge를 `git diff`로 비교 | 코드 |
| 19 | `#DEFEXRANK 100`은 RANK 2와 같다 | `P BMSPlayerRule.java:122` | 시험 `T LunaticRave2ComparisonTest.java:256-259`(표준 규칙이 RANK 2처럼 18 ms에 GR) |
| 20 | STOP·BPM은 노트 시각에 미리 반영되고 `#SCROLL`은 시각에 영향이 없다 | jbms-parser 소스 `Section.java:299-317, 542-562` | 로컬 소스 사본(`9c990466`)을 읽음. 배포에 든 `lib/jbms-parser.jar`와 같은 판인지는 **미확인** |

### 다른 게임의 반례

| 내용 | 출처 | 확인 |
|---|---|---|
| osu! 노트 시각은 곡 시작부터의 정수 ms | `ppy/osu-wiki` `85834aa` 파일 형식 문서의 `time` 항목 | 2027-01-01 공개 문서 열람 |
| StepMania: DELAY는 같은 줄의 노트보다 먼저, STOP은 나중에 처리 | `stepmania/stepmania` `825467bc` `src/TimingData.cpp:789-803, 959-975` | 소스 읽음. 실행 안 함 |
| Sonolus: 판정은 엔진이, 자료는 레벨이 맡음 | Sonolus 위키 Engine Specs → Overview | 2027-01-01 공개 문서 열람 |

[구동기 합의안](beatoraja/engine-agreement.md)의 HCN 주기(3-3)와 곡 중단(5-2)은 다른 게임의 예를 확인하지 못해 비워 두었다.

## 2. 코드와 문서·코드와 코드가 어긋나는 곳

모두 코드를 읽어 찾은 것이고 실행해서 본 것은 없다. 고치지 않았다.

| # | 내용 | 위치 | 영향 |
|---|---|---|---|
| A | **7키 bmson에서 주 규칙 Pulsus를 고르면 예외가 날 수 있다.** 선택 검사에 bmson 조건이 없는데, 판정기를 만들 때 BMS에서만 채우는 값을 쓴다 | `P PrimaryScoringSelection.java:78-100`, `P AbstractJudgeManager.java:165-166`, `PlayerResource.java:291, 307`, `P BMSPlayer.java:972` | 플레이 화면으로 못 들어갈 가능성. 미확인 |
| B | 레인 위 판정 범위 표시와 9키 놓친 노트 낙하는 규칙 전용 폭이 아니라 공통 표를 쓴다. LR2·Angolmois에서는 beatoraja 7키 폭이, Pulsus에서는 RANK와 무관한 폭이 보인다 | `P LaneRenderer.java:764, 919-931`, `P AbstractJudgeManager.java:253` | 표시만 다르고 판정은 맞다 |
| C | Angolmois의 오차 표시 범위는 `#RANK`와 무관하게 14/47/83/143으로 고정. 실제 폭은 RANK에 따라 바뀐다 | `P AngolmoisEngine.java:9, 68` | 표시만. 시험은 "환산된 좌표"라고 설명한다(`T PrimaryScoringTest.java:61-62`) |
| D | CN·HCN 끝의 늦은 BD 일부에 닿을 수 없다. 끝 표는 5키 250, 9키 283인데, 놓침 처리는 일반 노트 폭(5키 150, 9키 183)으로 먼저 끝난다(RANK 3) | `P JudgeProperty.java:14, 36`, `P JudgeManager.java:604-605, 644-645, 665-674` | 표에 적힌 폭과 실제가 다르다. 7·24키는 두 값이 같아 문제없음 |
| E | HCN 간격의 주석은 ms인데 값 200000은 마이크로초다 | `P JudgeManager.java:24-26` | 주석만 |
| F | LR2 시험 README는 주 규칙에서 EASY·NORMAL·HARD·HAZARD만 된다고 적지만, 보조에서는 ASSIST EASY·EX HARD도 바꿔서 실행한다는 말이 없다 | `test/resources/play/lunatic-rave2/README.md`, `P LunaticRave2GrooveGauge.java:18-24` | 설명 부족 |
| G | **주 규칙 Pulsus로 치면 건반 소리와 키 빔이 나오지 않는다.** 누름을 처리하는 길에서 소리와 빔을 부르기 전에 돌아간다. dev `b385d711`도 같다. 원본 Pulsus는 둘 다 낸다([견주기](compare/key-press.md)) | `P JudgeManager.java:302-305, 524-549`. 빔을 켜는 곳은 `P JudgeManager.java:453`과 `P LunaticRave2JudgeManager.java:245`뿐 | 플레이에 바로 느껴질 수 있다. 미확인 |
| H | 주 규칙 Angolmois로 치면 키 빔이 켜지지 않는다. 소리는 난다 | `P AngolmoisJudgeManager.java:35-55, 82-84` | 화면만. 미확인 |

## 3. 숫자 재대조 (자체 검토)

같은 작성자가 한 확인이며 독립 검토가 아니다. 사본이 아니라 커밋에서 바로 꺼낸 줄과 대조했다. 대조는 dev에서 했고, 0.9.0의 같은 줄과 내용이 같은지 다시 비교했다. 숫자 49개를 정규식으로 비교해 모두 맞았고, 그중 무작위로 뽑은 14개(시드 20270101)는 원문 줄을 눈으로도 봤다.

| # | 표의 값 | 코드 줄 | 결과 |
|---|---|---|---|
| 1 | 7키 NORMAL 20→80, -3/-6/-2 | `P GaugeProperty.java:89` | 일치 |
| 2 | LR2 HARD -6d/-10d/-2d | `P LunaticRave2Rules.java:72` | 일치 |
| 3 | 5키 NORMAL 기준 75 | `P GaugeProperty.java:79` | 일치 |
| 4 | Pulsus NORMAL -2/-6/-2 | `P GaugeProperty.java:127` | 일치 |
| 5 | beatoraja HARD 회복 상한 (2T-320)/N, 0.15 | `P GrooveGauge.java:130` | 일치 |
| 6 | 7키 ±20/±60/±150/-280+220/-150+500 | `P JudgeProperty.java:23` | 일치 |
| 7 | LR2 HAZARD 빈 POOR 0 | `P LunaticRave2Rules.java:74` | 일치 |
| 8 | Angolmois 놓침 -30/512 (5.86%p) | `P AngolmoisEngine.java:223` | 일치 |
| 9 | 9키 NORMAL 최대 120, 30→85 | `P GaugeProperty.java:99` | 일치 |
| 10 | 9키 RANK 배율 33/50/70/100/133 | `P JudgeProperty.java:251` | 일치 |
| 11 | LR2 HARD 32 미만 피해 0.6배 | `P LunaticRave2GrooveGauge.java:72` | 일치 |
| 12 | HCN 감소는 BD의 절반 | `P JudgeManager.java:281` | 일치 |
| 13 | Pulsus 이른 쪽 한계 1000 | `P PulsusNoteRules.java:6` | 일치 |
| 14 | HCN 증가는 GR의 절반 | `P JudgeManager.java:269` | 일치 |

`#RANK` 배율을 곱한 값, 기본 `#TOTAL`, LR2 피해 배율은 코드의 식을 Python으로 옮겨 계산한 값이다. 게임에서 나온 값이 아니다.

## 4. 분야별 주장의 근거

### 속성을 찾는 방법과 기록

| 주장 | 근거 | 수준 |
|---|---|---|
| chicken_manu에서 가져온 방법 5개 | 공개 문서 `docs/survey/formats/chart-units.md` 1·3·5절, `format-checks.md` 3절, `docs/cataloging/schema.md` 2절 (`8e554303`) | 문서 |
| chick-pkg에서 가져온 방법 5개 | 명세 색인 4.3절, 명세 01 2.1·6절, 명세 02 5.2절 | 문서(명세) |
| `#TOTAL`이 없으면 기본값으로 덮어씀 | `P BMSPlayerRule.java`의 `validate`, 덮어쓰기 전 값은 `:33-44` | 코드 |
| `#RANK` 원문은 따로 남고 없으면 `null` | `P SecondaryJudging.java:82`, `T PulsusComparisonTest.java:306` | 코드와 시험 파일. 파서 안쪽은 읽지 않음 |
| `gauge2P = -1`이 두 뜻 | `ReplayData.java:57-59`, `P BMSPlayer.java:1343` | 코드 |
| `scoringFrameUs = 0`이 두 뜻 | `P BMSPlayer.java:1347`, `ReplayData.java:65` | 코드 |
| `scoringRuleVersion` 기본값 1 | `ReplayData.java:64`. 옛 기록은 규칙 ID가 없어 먼저 걸러진다(`P PrimaryScoringSelection.java:36-38`) | 코드 |
| 최고 기록 표에 규칙 ID, 판, 만점 열이 없음. 플레이마다의 기록에는 규칙 이름과 장치 종류가 있음 | `ScoreDatabaseAccessor.java:67-95`, `ScoreDataLogDatabaseAccessor.java:75-77, 102-104` | 코드 |
| 만점은 플레이 때 계산 | `P PrimaryScoringSelection.java:14-27` | 코드 |

### 곡과 묶음

| 주장 | 근거 | 수준 |
|---|---|---|
| 점수·리플레이는 SHA-256으로 찾음 | `ScoreDatabaseAccessor.java:67, 159`, `PlayDataAccessor.java:886, 891` | 코드 |
| `charthash`는 저장만 하고 점수에 쓰지 않음 | `song/SongData.java:247`, 저장소 전체 검색 | 코드(검색) |
| 소리·영상 캐시는 크기와 수정 시각까지 비교 | `song/SongResources.java:123-127`, `audio/AbstractAudioDriver.java:823`, `play/bga/BGAProcessor.java` | 코드 |
| 플레이 중 막는 것은 DB 쓰기 | `MainController.java:324, 791-799, 1149-1152` | 코드 |
| 플레이 중임을 알리는 통지가 규약에 없음 | `docs/song-downloader-protocol-ja.md` 4절 | 문서 |
| 채보 폴더 아래는 등록하지 않음 | `song/SQLiteSongDatabaseAccessor.java:1763-1766, 1831-1833` | 코드. 전체 갱신 결과는 미확인 |
| 재시도는 채보만 다시 읽음 | `PlayerResource.java:504-513`, `BMSResource.java`의 `setBMSFile` | 코드. 새 채보에 옛 소리가 붙는지는 미확인 |
| 재생 중인 영상 때문에 교체가 실패할 수 있음 | `video/FFmpegProcessor.java:186, 381`이 파일을 직접 엶 | 추론. Windows에서 확인하지 않음 |
| chick-pkg의 교체·복구 절차 | chick-pkg 명세 04 1~2절 | 문서(명세) |

### 본체

| 주장 | 근거 | 수준 |
|---|---|---|
| PortAudio의 모든 출력 장치가 실패하면 저장한 방식도 OpenAL이 된다 | 장치별 시도는 `audio/PortAudioDriver.java:477-507`. 그 뒤 `MainController.java:229-233`에서 설정을 바꾸고 `:825, 890`에서 종료할 때 저장. 되돌리는 코드는 `setDriver(` 검색에서 없음 | 코드. 실행 안 함 |
| 컨트롤러 방식은 다른 방식으로 바꾸지 않는다 | `docs/controller-backends.md`, 각 관리자 경고 문구 | 문서, 코드 |
| 다운로더는 3번까지 다시 켠다 | `SongDownloadService.java:41, 422-444`, 규약 v1 3.4절 | 코드, 문서 |
| 설정의 모르는 속성은 다음 저장 때 사라진다 | `Config.java:921, 945`. 규약 문서 11절도 `ipfsurl`이 그렇게 된다고 적음 | 코드, 문서 |
| IR 시간 제한과 늦은 결과 처리 | `docs/ir-worker-recovery.md` | 문서 |
| 곡 DB에 이용자 값이 섞여 있음 | `SQLiteSongDatabaseAccessor.java:973-990`, `SQLiteSongDatabaseAccessor.java:126, 144` | 코드 |

### 행동과 조건

| 주장 | 근거 | 수준 |
|---|---|---|
| 실패 화면의 다시 시작 조건 | `P BMSPlayer.java:846-861` | 코드 |
| START 또는 SELECT와 건반 | `P ControlInputProcessor.java:94-139, 178-208`. 판정은 `P AbstractJudgeManager.java:324-346`에서 따로 읽음 | 코드. 같은 누름이 판정도 받는다 |
| 리플레이 입력은 사람의 입력과 같은 판정 경로로 들어간다 | `P KeyInputProccessor.java:226-235` | 코드 |
| `no_speed`가 걸리는 곳 | `P BMSPlayer.java:556-559, 1256-1258`, `P LaneRenderer.java:109-115` | 코드 |
| 부정 조건의 답이 갈림 | `skin/property/BooleanPropertyFactory.java:95-107, 399-403, 627-628` | 코드. 곡 정보가 없는 화면에서 실제로 보이는지는 미확인 |
| 점수와 리플레이의 칸 | `PlayDataAccessor.java:343-349, 471-488, 894-914` | 코드 |
| panel 값의 뜻이 반대 | `docs/lr2-select-panels.md`, `docs/keyconfig-skin.md` | 문서 |

### 분야별 규약

| 주장 | 근거 | 수준 |
|---|---|---|
| 7키 밖의 보조 `pulsus`는 폭만 Pulsus | `P SecondaryJudging.java:80-86`, `P JudgeManager.java:53-83` | 코드. 시험은 찾지 못함 |
| 그때 `#RANK`를 쓰지 않음 | `P JudgeManager.java:60`, `P AbstractJudgeManager.java:235` 부근의 `usesChartJudgeRank` | 코드 |
| 7키에서도 게이지 셋은 beatoraja 것 | `P PulsusGrooveGauge.java:65-71` | 코드 |
| 게이지 그래프는 키 수를 보지 않음 | `P SecondaryScoringRule.java:27-35` | 코드. 화면에 실제로 어긋나 보이는지는 미확인 |
| 컨트롤러 방식 다섯 가지의 조건 | `docs/controller-backends.md` | 문서 |
| 안쪽 폴더를 직접 가리킨 갱신에서 등록될 수 있음 | `song/SQLiteSongDatabaseAccessor.java:1786-1833`을 읽은 추론 | 추론. 미확인 |

### 메타 범주

| 주장 | 근거 | 수준 |
|---|---|---|
| 사이버미디어 모델의 네 요소와 대상·과정의 구별 | Aarseth & Calleja 2015, 6절 | 원문 읽음 |
| 네 층과 열두 하위 층, 메커닉과 규칙의 구별 | Aarseth & Grabarczyk 2018, 모델 소개와 마지막 사례 | 원문 읽음 |
| 두 모델을 beatoraja에 놓은 것 | 이 명세의 해석 | 해석. 다른 사람이 검토하지 않음 |
| 같은 기호와 기계 체계라도 매체가 다르면 플레이가 달라짐 | Aarseth & Calleja 2015, 6.3절 | 원문 읽음 |
| Angolmois의 1 ms 프레임은 원본의 SDL 읽기를 바꾼 것 | `P AngolmoisEngine.java:7-10` | 코드 주석 |
| LR2 판정기는 LR2가 읽던 방식대로 1 ms마다 처리 | `P LunaticRave2JudgeManager.java:13-15` | 코드 주석 |
| 장치 종류는 배정한 키 수로 정해짐 | `input/BMSPlayerInputProcessor.java:399-412` | 코드 |
| 화면 주기에 따라 판정 시각이 뭉칠 수 있음 | `docs/windows-keyboard-timing.md`, `docs/keyboard-events.md` | 문서. 재지 않음 |
| 실패 화면의 길이는 스킨이 정함 | `P BMSPlayer.java:862, 1067`, `P PlaySkin.java:101` | 코드 |

### 판이 바뀌어도 그대로인 것

옛 커밋 `641d7d07`에서 알려진 동작을 기준 커밋에서 다시 확인했다.

| 동작 | 지금 | 근거 |
|---|---|---|
| HCN 간격 200000 µs | 그대로 | `P JudgeManager.java:26` |
| 게이지가 0이면 실패, 기준 이상이면 클리어 | 그대로이나 규칙마다 달라졌다(LR2 2 미만, Pulsus 중단 없음) | `P AbstractGrooveGauge.java:182-187` |
| 생존→NORMAL 전환은 함께 계산하던 NORMAL 값을 쓴다 | 그대로 | `P BMSPlayer.java:1482-1486` |
| 재시도 때마다 채보를 다시 해석 | 그대로 | `P BMSPlayer.java:860` |
| 보조 옵션이면 같은 배치로 재시도 불가 | 그대로이나 BATTLE은 예외 | `P BMSPlayer.java:849-851` |

## 5. 직접 돌려 볼 사례

설치본이 아니라 복사한 폴더와 연습용 프로필에서 한다.

공통: 7키 단곡, 배치 옵션 없음, 보조 옵션 없음, 게이지 자동 전환 "없음", 롱노트 모드 LN. 주 규칙은 런처에서 키 수별로 고른다. 소리 파일은 없어도 된다. 연습용 프로필에서 하는 편이 좋다.

### 사례 1. STOP 중에 늦게 누르기

```
#PLAYER 1
#BPM 120
#RANK 2
#TOTAL 300
#WAV01 tap.wav
#STOP01 96
#00109:01
#00119:01
#00319:01
```

- 조건: 게이지 NORMAL. 첫 노트와 1초짜리 STOP이 같은 자리에 있다.
- 조작: 첫 노트가 판정선에 닿아 화면이 멈춘 뒤 **약 0.5초** 기다렸다가 7번 키를 누른다. 규칙만 바꿔 반복한다.
- 기대 결과: Angolmois는 가장 좋은 판정. beatoraja(늦은 쪽 210 ms), LR2·Pulsus(200 ms)는 누르기 전에 놓침 POOR.

### 사례 2. 롱노트를 끝까지 넘겨서 누르기

```
#PLAYER 1
#BPM 120
#RANK 2
#TOTAL 300
#WAV01 tap.wav
#00159:01
#00259:01
#00419:01
```

- 조건: 게이지 NORMAL.
- 조작: 롱노트 시작을 맞춰 누르고, 끝난 뒤 **약 1초 더** 누르고 있다가 뗀다. 마지막 노트는 맞춰 친다.
- 기대 결과: beatoraja와 LR2는 시작 판정 하나만 나오고 콤보 유지(총 노트 2). Pulsus는 끝이 POOR로 따로 나오고 콤보가 끊긴다(총 노트 3). Angolmois는 놓침이 하나 늘고 콤보가 끊긴다(총 노트 2).

### 사례 3. HARD로 아무것도 누르지 않기

```
#PLAYER 1
#BPM 120
#RANK 2
#TOTAL 300
#WAV01 tap.wav
#00119:01010101
#00219:01010101
#00319:01010101
#00419:01010101
#00519:01010101
#00619:01010101
#00719:01010101
#00819:01010101
#00919:01010101
#01019:01010101
```

- 조건: 게이지 HARD, 노트 40개.
- 조작: 아무 키도 누르지 않는다.
- 기대 결과: LR2는 2번째 놓침에서 끝난다. beatoraja는 14번째에서 끝난다. Pulsus는 12번째에 0%가 되지만 곡이 끝까지 가고 결과만 FAILED. Angolmois를 고르면 게이지가 맞지 않아 beatoraja 규칙으로 바뀐다.

### 사례 4. 본체

1. **오디오**: 오디오를 `PortAudio`로 고른다. 먼저 없는 장치 이름을 `config_sys.json`에 적고 켰다 끈다. 기대 결과: 기본 장치로 소리가 나고 적은 이름은 그대로다. 다음에는 복사한 폴더의 `natives`에서 jportaudio 파일을 빼고 켰다 끈다. 기대 결과: `OpenAL`로 소리가 나고 파일의 오디오 방식도 `OpenAL`로 바뀌어 있다.
2. **모르는 속성**: `config_sys.json`에 `"testKey": 1`을 더하고 게임을 켰다 끈다. 기대 결과: `testKey`가 사라진다.
3. **비어 있음**: `tableURL`을 빈 목록 `[]`으로 바꾸고 켰다 끈다. 다음에는 `tableURL` 줄을 지우고 켰다 끈다. 기대 결과: 앞은 빈 채로 남고, 뒤는 기본 목록이 채워진다.

### 사례 5. 행동과 조건

1. **칠 때와 바꿀 때**: 7키 일반 플레이에서 START를 누른 채 노트에 맞춰 건반을 친다. 기대 결과: 속도가 바뀌면서 판정도 나온다.
2. **다시 하기**: 단곡에서 RANDOM으로 실패한 뒤 SELECT를 누른다. 같은 배치로 시작한다. 보조 옵션을 켜고 되풀이한다. 기대 결과: 배치가 바뀌고, 화면에 이유가 나오지 않는다.
3. **코스의 칸**: 단위 인정이 아닌 코스를 정규 배치로 마치고 리플레이를 저장한 뒤, RANDOM으로 한 번 더 한다. 기대 결과: 점수는 따로 남고, 같은 번호의 리플레이는 하나를 함께 쓴다.

### 사례 6. 분야별 규약

보조 규칙에 `pulsus`를 켠다.

1. **키 수**: 7키 채보와 5키 채보를 하나씩 친다. 둘 다 짧은 롱노트를 넣는다. 기대 결과: 7키에서는 `pulsus`의 총 노트 수가 롱노트 수만큼 많고, 5키에서는 beatoraja와 같다.
2. **게이지**: 7키에서 게이지를 HARD와 EX HARD로 바꿔 가며 일부러 놓친다. 기대 결과: HARD에서는 0이 되어도 끝나지 않고, EX HARD에서는 beatoraja와 같은 값으로 움직인다.
3. **키 변환**: 7키 채보를 9키로 바꿔 친다. 기대 결과: 1의 5키와 같은 모습이 된다.

### 사례 7. 물질 매체

같은 키보드, 같은 채보, 같은 규칙으로 한다. 게이지는 NORMAL.

1. **화면 주기**: VSync를 끄고 최대 FPS를 30과 240으로 바꿔 가며 같은 채보를 친다. 볼 것: 판정의 흩어짐이 달라지는지. 정확히 재려면 `docs/windows-keyboard-timing.md`의 방법을 쓴다.
2. **컨트롤러 방식**: 컨트롤러가 있으면 `controllerBackend`를 `SDL`과 `SDL_ASYNC`로 바꾸고, 최대 FPS 30에서 아주 짧게 여러 번 두드린다. 기대 결과: `SDL`에서 놓치는 누름이 더 많다.
3. **기록에 남는 장치**: 건반을 대부분 컨트롤러에 배정하고 나머지 하나만 키보드에 배정한 뒤, 키보드로 그 하나만 친다. 기대 결과: 플레이마다의 기록에는 컨트롤러로 남는다.

### 사례 8. 누름의 응답

소리 파일이 있는 7키 채보를 쓴다. 롱노트는 LN, 게이지는 NORMAL.

1. 주 규칙을 beatoraja, LR2, Angolmois, Pulsus로 바꿔 가며 같은 부분을 친다. 기대 결과: beatoraja와 LR2는 소리와 키 빔이 모두 나온다. Angolmois는 소리만 난다. Pulsus는 둘 다 없고 배경음만 난다.
2. 노트가 없는 곳에서 건반을 누른다. 기대 결과: beatoraja는 바로 앞에 지나간 노트의 소리가 난다.
3. 런처에서 `WINDOW HOLD`를 켜고 START를 누르지 않은 채 친다. 기대 결과: 건반을 칠 때마다 하이스피드가 바뀐다.

## 6. 못 확인한 것

- 실제 플레이 결과 전부. 게임도 시험도 돌리지 않았다.
- nanasi 1552의 판정 폭, 노트 선택, 롱노트, 지뢰, `#RANK` 반영.
- 읽은 jbms-parser 소스가 배포 파일 `lib/jbms-parser.jar`와 같은 판인지.
- 어긋남 A가 실제로 예외를 내는지, 그때 화면이 어떻게 되는지.
- 속도·배치 변경 옵션을 함께 쓴 Angolmois. 채보를 바꾼 뒤에도 BPM과 STOP은 원문에서 다시 읽으므로 어긋날 여지가 있다 (`P AngolmoisChart.java:80-102`).
- Angolmois, LR2 원본의 동작. 코드가 적은 출처만 봤고 원본과 대조하지 않았다. Pulsus 원본은 건반 누르기만 소스로 대조했고([견주기](compare/key-press.md)), 나머지는 대조하지 않았다.
- `OpenAL`과 `AudioDevice`를 못 열 때의 동작.
- 코스 도중 게임을 끄면 되돌리기 전의 게이지 선택이 저장되는지.
- 리플레이, 점수 DB, 난이도표 파일을 읽지 못했을 때의 처리.
- 스킨이 정한 실패 화면 시간에 따라 바로 다시 하기가 실제로 막히는지.
- 각 분야의 차이를 모두 모았는지. 지금은 분야마다 일부만 분해했다([분야별 규약](beatoraja/field-conventions.md) 10절).
- MIDI에서 짧은 누름을 실제로 놓치는지.

돌려 보면 좋은 기존 시험(실행하지 않음): LR2 비교 묶음, `AngolmoisComparisonTest`(C 컴파일러 필요), `PulsusComparisonTest`, `PrimaryScoringTest`, `SecondaryJudgingTest`, `Nanasi1552ComparisonTest`.

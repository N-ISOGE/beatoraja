# 다른 구동기와 견주기: 건반 누르기

[← 목차](../README.md)

상태: **제안. 채택된 항목은 없다.** 다른 구동기가 다르게 한다고 틀린 것으로 보지 않는다.
확인 수준: 공개 소스를 읽은 **자체 검토**다. 어느 구동기도 실행하지 않았다.

[건반 누르기](../beatoraja/action-key-press.md) 5절의 질문 12개를 다른 BMS 구동기에 그대로 물어, 이 틀이 beatoraja 밖에서도 통하는지 본다. 첫 예는 Pulsus다.

## 1. 견줄 구동기

판을 고정하려고 커밋을 적는다. 옮겨 온 규칙이 아니라 **원본**을 본다.

| 구동기 | 저장소와 커밋 | 건반 누르기 |
|---|---|---|
| beatoraja 0.9.0 | `exch-bms2/beatoraja` `8223d817` | 적음 |
| Pulsus | `GoaLitiuM/Pulsus` `da7ad440` | 적음 (2절) |
| OpenLR2 | `GOMazk/OpenLR2` `cba1b876` | 아직 |
| Angolmois | `lifthrasiir/angolmois` `625f8431`, `lifthrasiir/angolmois-rust` `1da1bd48` | 아직 |
| raindrop | `zardoru/raindrop` `662dd11f` | 아직 |
| Bemuse | `bemusic/bemuse` `4bf3e7d9` | 아직 |
| lunaticvibes | `m8nscape/lunaticvibes` `f6286f31` | 아직 |
| RhythmGame | `Bobini1/RhythmGame` `b1913175` | 아직 |
| bmz-player | `hyrorre/bmz-player` `b5f3d1dd` | 아직 |
| LR2oraja Endless Dream | `seraxis/lr2oraja-endlessdream` `30a26928` | 아직 |

## 2. Pulsus

파일 경로는 그 저장소의 `Pulsus/` 기준이다. beatoraja 쪽의 근거는 [건반 누르기](../beatoraja/action-key-press.md)에 있다.

| # | 질문 | beatoraja 0.9.0 | Pulsus | Pulsus의 근거 |
|---|---|---|---|---|
| 1 | 어느 조건에서 어떤 행동이 되나 | START나 SELECT와 함께면 행동이 늘어난다 | 키에 배정한 행동이 된다. 함께 누르는 조건은 없다 | `Scenes/GameplayScene.cs:150-194` |
| 2 | 두 행동이 함께 일어날 수 있나 | 예. 노트 치기와 하이스피드 | 같은 키에 둘을 배정했을 때만 | `Input/InputMapper.cs:94-98, 116-157` |
| 3 | 받지 않는 때와, 그때 알려 주는지 | 자동 연주, 리플레이, 조정 창. 알리지 않는다 | 자동 연주. 레인 키를 아예 잇지 않는다. 알리는 곳은 찾지 못함 | `Scenes/GameplayScene.cs:179-193` |
| 4 | 밀려서 감당할 수 없으면 | 게임을 끝낸다 | 따로 처리하지 않는다. 쌓인 사건을 모두 읽어 마지막 상태만 남긴다 | `Game.cs:149-153`, `Input/InputManager.cs:60-67` |
| 5 | 노트를 못 잡은 누름 | 규칙마다 다르다. 소리, 빈 POOR | 소리와 키 빔이 나온다. 다음 노트가 0.2초보다 멀고 1초 안이면 POOR 하나가 더해지고 게이지가 준다. 콤보는 그대로다 (RANK 2의 폭) | `Gameplay/EventPlayers/Player.cs:68-148`, `Gameplay/BMS/BMSJudge.cs:281-286, 340-341` |
| 6 | 같은 레인의 다른 장치나 방향을 이미 누르고 있으면 | Angolmois 규칙만 무시한다 | 새 누름으로 받는다. 하나의 축 전체를 한 행동으로 묶은 배정(`Axis1X` 등)이면 이어진 누름이다 | `Scenes/GameplayScene.cs:209-236`, `Input/InputMapper.cs:86-89` |
| 7 | "눌렸다"를 무엇으로 알려 주나 | 건반 소리와 키 빔. 규칙에 따라 빠진다 | 건반 소리와 키 빔. **맞혔는지와 상관없이 나온다** | `Gameplay/EventPlayers/Player.cs:73-74, 130-147`, `Gameplay/EventPlayers/Skin.cs:290-294` |
| 8 | 헛친 누름도 남나 | 리플레이와 누른 수에 남는다 | 5의 POOR 수에만 남는다. 플레이가 끝난 뒤 남기는 기록은 소스에서 찾지 못함 | `Gameplay/BMS/BMSJudge.cs:284` |
| 9 | 함께 일어난 다른 행동도 남나 | 아니요 | 바꾼 스크롤 시간이 설정값에 들어간다. 플레이의 기록은 아니다 | `Scenes/GameplayScene.cs:161-177` |
| 10 | 시각은 언제의 것인가 | 읽기 시작한 때. MIDI만 들어온 때 | 사건의 시각을 쓰지 않는다. **게임이 직전 갱신까지 나아간 시각**이다 | `Scenes/GameplayScene.cs:238-242`, `Gameplay/EventPlayers/Judge.cs:40-44`, `Gameplay/BMS/BMSJudge.cs:170` |
| 11 | 짧은 누름을 놓치나 | 장치와 읽는 곳에 따라 다르다 | 놓칠 수 있다. 한 번에 읽은 사건 안에서 눌렀다 떼면 마지막 상태만 남는다. 갱신은 기본 1초에 2000번이지만 화면 그리기와 같은 차례로 돈다 | `Input/InputManager.cs:60-63`, `Game.cs:143-181`, `Shared/Settings.cs:60` |
| 12 | 너무 빠른 반복을 버리나, 미루나 | 키보드와 버튼은 미룬다 | 둘 다 아니다. 걸러 내는 곳이 없다 | `Input/InputMapper.cs:116-157` |

5의 0.2초는 `#DEFEXRANK`에 따라 달라진다. 1초는 바뀌지 않는다 (`Gameplay/BMS/BMSJudge.cs:153-157`).

## 3. 견주면서 드러난 것

**beatoraja에 대해**

- 원본 Pulsus는 누를 때마다 소리와 키 빔을 낸다. 그러므로 beatoraja에서 주 규칙 Pulsus로 쳤을 때 둘이 빠지는 것은 **원본을 따른 것이 아니다.** 원래 의도는 여전히 알 수 없다([확인 기록](../verification.md) 2절 G).

**틀에 대해**

질문 12개에 모두 답을 적을 수 있었다. 다만 답 하나에 둘이 섞이는 곳이 세 군데 있었다.

| 섞인 것 | 나눌 것 | 까닭 |
|---|---|---|
| 5, 7의 "소리" | **소리를 고르는 기준**과 **판정할 노트를 고르는 기준** | Pulsus는 이미 판정한 노트까지 포함해 앞뒤 2초에서 가장 가까운 것의 소리를 내고, 판정은 남은 노트에서 따로 고른다 (`Gameplay/EventPlayers/Player.cs:79-128`, `Gameplay/BMS/BMSJudge.cs:196-217`) |
| 10의 "시각" | **누른 시각을 재는 때**와 **판정에 쓰는 시각** | Pulsus는 누른 시각을 재지 않고, 게임이 나아간 시각만 쓴다 |
| 6의 "이미 누르고 있으면" | 누를 때와 **하나만 뗄 때** | Pulsus는 둘 중 하나만 떼어도 뗀 것으로 판정한다 (`Scenes/GameplayScene.cs:222-236`, `Gameplay/BMS/BMSJudge.cs:179-194`) |

구동기 하나만 본 결과라서 질문 목록은 아직 고치지 않는다. 다른 구동기에서도 같은 곳이 섞이면 그때 나눈다.

## 4. 더할 때

- 구동기마다 2절과 같은 표를 하나씩 더한다. 근거는 고정한 커밋의 `파일:줄`로 적는다.
- "미확인"과 "해당 없음"을 나눈다. 찾지 못한 것은 "없다"가 아니라 "찾지 못함"으로 적는다.
- 질문에 답할 수 없거나 답 하나에 둘이 섞이면 3절에 적는다. 그것이 틀을 고칠 재료다.

# 참고 문헌과 선례

[← 목차](../README.md)

읽은 범위를 함께 적는다. 읽지 못한 것은 근거로 쓰지 않았다.

## 게임 연구

| 문헌 | 쓴 곳 | 읽은 범위 |
|---|---|---|
| Espen Aarseth, Gordon Calleja (2015), [The Word Game: The ontology of an indefinable object](https://www.um.edu.mt/library/oar/handle/123456789/26620), FDG 2015 | 사이버미디어 모델의 네 요소, 대상과 과정, World of Warcraft와 체스의 예 | 초록, 1~3절 앞부분, 6~7절 본문 |
| Espen Aarseth, Paweł Grabarczyk (2018), [An Ontological Meta-Model for Game Research](https://dl.digra.org/index.php/dl/article/view/973), DiGRA 2018 | 네 층과 열두 하위 층, 메커닉과 규칙의 구별 | 본문 대부분. 결론 끝과 참고 문헌은 읽지 않음 |
| Espen Aarseth (2011), ["Define Real, Moron!" Some Remarks on Game Ontologies](https://publishup.uni-potsdam.de/files/5044/digarec06_S050_069.pdf), DIGAREC Keynote-Lectures 2009/10 | 게임을 정의하기보다 **차이를 모형으로 만든다**는 방향 | 초록만. 본문은 글자가 깨져 읽지 못함 |

더 볼 후보(본문을 읽지 못함): Michael S. Debus, [Unifying Game Ontology: A Faceted Classification of Game Elements](https://pure.itu.dk/en/publications/unifying-game-ontology-a-faceted-classification-of-game-elements/) (IT University of Copenhagen 박사논문). 게임 전체가 아니라 요소를 여러 측면으로 나누어 분류한다고 소개되어 있어, 이 명세의 "부품과 조건"과 견줄 만하다.

"루도-존재론"은 이 명세에서 게임 존재론(game ontology)을 가리키는 말로 본다. 위 문헌에서 따로 정의한 용어로는 확인하지 못했다.

## 속성과 스키마의 선례

| 자료 | 쓴 곳 |
|---|---|
| [chicken_manu](https://github.com/N-ISOGE/chicken_manu) `8e554303`: [길라잡이](https://github.com/N-ISOGE/chicken_manu/blob/8e554303/docs/index.md), [채보 단위](https://github.com/N-ISOGE/chicken_manu/blob/8e554303/docs/survey/formats/chart-units.md), [추가 확인 사항](https://github.com/N-ISOGE/chicken_manu/blob/8e554303/docs/survey/formats/format-checks.md), [스키마 검토](https://github.com/N-ISOGE/chicken_manu/blob/8e554303/docs/cataloging/schema.md) | 행위를 매개하는가로 대상을 나누는 기준, 여러 게임을 견주어 속성을 찾는 방법 |
| [chick-pkg](https://github.com/N-ISOGE/chick-pkg) `0f97dbde`: [명세 색인](https://github.com/N-ISOGE/chick-pkg/blob/0f97dbde/specs/README.md)과 명세 01~04 | 속성을 형식, 기본값, 뜻으로 정의하고 판을 관리하는 방법 |

두 프로젝트는 맞춰야 할 상대가 아니라 방법의 선례다.

## 다른 게임의 사례

| 사례 | 출처 |
|---|---|
| osu!는 노트 시각을 곡 시작부터의 정수 ms로 적는다 | [파일 형식](https://github.com/ppy/osu-wiki/blob/85834aa/wiki/Client/File_formats/osu_%28file_format%29/en.md) |
| StepMania에는 STOP과 DELAY가 따로 있다 | [TimingData.cpp 789-803행](https://github.com/stepmania/stepmania/blob/825467bc/src/TimingData.cpp#L789-L803) |
| Sonolus는 판정을 엔진이 맡고 레벨은 자료를 준다 | [엔진 개요](https://wiki.sonolus.com/engine-specs/overview) |

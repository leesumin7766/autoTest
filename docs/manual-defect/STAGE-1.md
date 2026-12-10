# 1단계 — 상담자료 6종 역할과 01 일괄 등록

## 목표

01 자료 등록에서 상담자료 6종을 한 번에 올릴 수 있게 한다. 새로 추가하는 3종은 **보관과 이후 Claude 단계용**이다. 기존 Jev 사전 점검·AI 전달·메뉴트리·TC·제품 설명 흐름은 지금과 똑같이 동작해야 한다.

| 역할 코드 | 화면 이름 | 필수 | 기존 흐름(Jev 전달 등) 포함 |
|---|---|---|---|
| CONSULTATION | 상담서 | 선택 | 아니오 (신규) |
| AGREEMENT | 시험합의서 | 선택 | 예 (기존) |
| FUNCTION_LIST | 기능리스트 | 필수 | 예 (기존) |
| MANUAL | 사용자 매뉴얼 | 필수 | 예 (기존) |
| PRODUCT_INFO | 제품 정보 기재사항 | 선택 | 아니오 (신규) |
| PRODUCT_DESCRIPTION | 제품설명서 | 선택 | 아니오 (신규) |

## 백엔드 (test-management-service)

1. `domain/submission/SubmissionType`에 `CONSULTATION`, `PRODUCT_INFO`, `PRODUCT_DESCRIPTION`을 추가한다. 기존 세 값의 이름은 바꾸지 않는다.
   - "기존 흐름에 포함되는 역할"(AGREEMENT, FUNCTION_LIST, MANUAL)을 한 곳에서 판별하는 메서드(예: `isCorePipelineRole()`)를 enum에 둔다. 아래 모든 필터는 이 메서드를 쓴다.
2. `SubmissionPersistenceService`
   - `deliveryDocuments`: 새 역할 문서를 항상 제외한다. 기존 AGREEMENT 처리 규칙은 유지한다.
   - `hasAllReadyDocuments`: 새 역할 문서는 무시하고 기존 역할만 같은 규칙으로 판단한다. 지금은 문서 수가 4 이상이면 false가 되는데, 새 역할 때문에 false가 되면 안 된다.
   - `refreshSetStatus`(두 오버로드 모두): 세트의 FAILED·PARSED 판정은 기존 역할만 본다. 새 역할 문서의 파싱 실패는 그 문서 행에만 남고 세트를 FAILED로 만들지 않는다.
3. **기존 세트의 `DocumentDigest`가 바뀌면 안 된다.** `DocumentDigest.of(...)`를 부르는 모든 곳(PlaywrightSetupService, ProductDescriptionService/Worker, FunctionalMenuService, MenuTreeService, TcGenerationService, UploadedMenuService, AiDocumentDeliveryService 등)을 확인한다. 입력이 `deliveryDocuments(...)`나 역할 필터를 거치지 않으면 기존 역할만 넘기도록 고친다. 새 문서를 추가해도 사전 점검·메뉴트리·TC의 "문서가 바뀌었음" 판정이 생기면 안 된다.
4. ai-service로 보내는 요청(`document-intakes`, preflight, TC 생성 등)에는 새 역할이 들어가지 않아야 한다. ai-service 코드는 바꾸지 않는다(그쪽은 `Literal["AGREEMENT","FUNCTION_LIST","MANUAL"]`로 검증하므로, 새 역할이 들어가면 422가 난다).
5. 기존 API(`POST /api/submissions`, `POST /{id}/files`, `POST /{id}/files/{role}/replace`)는 새 역할 값을 그대로 받으면 된다. DB의 `submission_files.role`은 VARCHAR(30)에 CHECK가 없으므로 마이그레이션은 필요 없다. 역할당 파일 1개(UNIQUE) 규칙은 유지한다.
6. `ManualReviewService`(06)는 MANUAL만 쓰므로 변경하지 않는다.

### 테스트 (JUnit, 기존 테스트 스타일을 따른다)
- 새 역할 문서가 FAILED여도 기존 3종이 PARSED면 세트가 PARSED.
- 새 역할 문서가 있어도 `hasAllReadyDocuments`·`deliveryDocuments` 결과가 기존과 같다.
- 새 역할 문서 추가 전후로 `DocumentDigest.of(deliveryDocuments(...))`가 같다.
- 기존 테스트가 모두 통과한다.

## 프론트엔드 (frontend/src/App.tsx 중심)

1. `Role` 타입과 `roles` 목록을 6종으로 늘린다. 표시 순서: 상담서, 시험합의서, 기능리스트, 사용자 매뉴얼, 제품 정보 기재사항, 제품설명서. 카드의 상태 문구는 필수/선택을 위 표대로 보여 준다.
2. **일괄 등록 영역**을 카드 목록 위에 둔다.
   - 여러 파일을 한 번에 끌어다 놓거나 선택할 수 있다(`multiple`, drag & drop). 허용 형식·크기는 기존과 같다.
   - 파일명으로 종류를 추정해 해당 카드에 넣는다. 규칙(위에서부터 먼저 맞는 것):
     1. `제품설명서` 또는 `제품 설명서` → PRODUCT_DESCRIPTION
     2. `기재사항`, `제품정보`, `제품 정보` → PRODUCT_INFO
     3. `상담` → CONSULTATION
     4. `합의서` → AGREEMENT
     5. `기능리스트`, `기능 리스트`, `기능목록`, `기능 목록`, `기능명세` → FUNCTION_LIST
     6. `매뉴얼`, `메뉴얼`, `manual`(대소문자 무시), `취급설명서`, `사용자설명서`, `사용설명서` → MANUAL
   - 추정 못 한 파일, 같은 종류로 두 개 이상 추정된 파일은 "종류 확인 필요" 목록에 남기고, 사용자가 종류를 고르는 선택 상자를 준다. 사용자가 고른 값이 추정보다 우선한다.
   - 각 카드의 기존 "파일 선택" 버튼도 그대로 동작한다.
3. 업로드는 기존 `uploadRoles`/`sendFile` 흐름을 그대로 쓴다(역할별 순차 요청). 필수 2종(기능리스트·매뉴얼) 누락 경고 대화상자도 유지한다.
4. 사이드바 "자료 등록 0/3"과 본문 "문서 선택 0 / 3" 같은 개수 표시를 6종 기준으로 바꾼다. 필수 2종이 준비됐는지는 따로 알 수 있게 한다(예: `4/6 · 필수 2/2`).
5. 작업 복원(`restoreWorkspace`)이 새 역할 문서도 카드에 표시해야 한다.
6. `PreflightWarningDetails.tsx` 등 역할 이름표가 있는 곳에 새 역할 이름을 추가한다(사전 점검 경고에는 나오지 않지만 타입 오류가 없게).
7. 기존 화면 문구·스타일(App.css, workspace.css)을 따른다. 새 CSS는 최소로.

### 확인
- `npm --prefix frontend run lint`와 `npm --prefix frontend run build` 통과.
- 개발 화면(실행 중인 5175 등)에서 01 화면이 6개 카드와 일괄 등록 영역을 보여 주는지 확인. 실제 업로드는 하지 않는다(운영 구성 백엔드는 아직 새 역할을 모른다).

## 하지 않는 것
- DB 마이그레이션, ai-service·manual-review-service 변경, 운영 컨테이너 재빌드, 커밋.

## 검토 기록

**2026-12-07 승인** (검토: Opus, 구현: Haiku)

- 백엔드: `SubmissionType.isCorePipelineRole()` 하나로 기존 흐름 필터를 통일했다. `deliveryDocuments`·`hasAllReadyDocuments`·`refreshSetStatus`, 제품 설명 `verify`/워커가 기존 3종만 쓴다. `DocumentDigest.of` 호출처 전체를 점검했다(Playwright·메뉴트리·TC·업로드 메뉴·AI 전달은 이미 `deliveryDocuments` 경유, 제품 설명 2곳은 수정).
- 1차 검토에서 결함 1건: 기존 3종의 AI 전달이 PENDING/DELIVERED이면 새 역할의 FAILED 문서도 교체가 막혔다(컨트롤러·서비스·저장 3곳). 새 역할은 전달 상태와 무관하게 FAILED일 때 교체 가능하도록 수정, 회귀 테스트 `newRoleFailedDocumentStaysReplaceableWhileCoreDeliveryIsDelivered` 추가.
- 테스트: Java 200건 중 198 통과, 1 실패(기존 — 이 PC에 sample 통합문서 없음), 1 건너뜀. frontend lint(기존 경고만)·build 통과.
- 화면(5175): 카드 6개, 일괄 선택 영역, `0/6 · 필수 0/2` 표시 확인. 가짜 파일 9개로 종류 추정 확인(5종 자동 배치, 매뉴얼 2개는 중복으로·이름 없는 파일은 미확인으로 분류, 선택 상자로 배치, .exe 거부). 실제 업로드는 하지 않았다.
- 변경: MANUAL 표시 이름 "제품 매뉴얼" → "사용자 매뉴얼"(상담자료 명칭에 맞춤).
- 남은 것: 실행 중인 운영 구성 서버는 새 역할을 모른다. 재빌드 전까지 새 역할 실제 업로드 불가.

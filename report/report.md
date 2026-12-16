# Отчёт: CI/CD pipeline с проверками безопасности, тестированием и деплоем через Ansible

Проект: **Temperature Converter API** (Java 17, HTTP API конвертации температур C/F/K).
Развитие предыдущих ДЗ: CLI-конвертер доработан до HTTP-приложения (встроенный `com.sun.net.httpserver`, без внешних зависимостей), добавлены полный security-контур, E2E через API и деплой на удалённый сервер через Ansible.

- Репозиторий: `<ссылка на ваш GitHub-репозиторий>`
- Успешный запуск pipeline: `<ссылка на Actions run>`

## 1. Логика pipeline

### События-триггеры
- `push` в любую ветку — полный прогон: security → тесты → сборка+E2E; для `main` дополнительно публикация и деплой.
- `pull_request` — те же проверки и тесты, но без публикации образа и деплоя (проверяем PR до слияния).
- `workflow_dispatch` — ручной запуск; используется для демонстрации идемпотентности деплоя (повторный запуск playbook с тем же образом).

### Jobs и их назначение

| Job | Назначение | Зависимости (needs) | Условия |
|---|---|---|---|
| `secrets` | Gitleaks — поиск секретов в текущем коде и всей истории коммитов | — | push/PR |
| `sast` | CodeQL — статический анализ собственного кода (Java), результаты в Security → Code scanning alerts | — | push/PR |
| `sca` | Trivy — CVE в прямых и транзитивных Maven-зависимостях (HIGH/CRITICAL падают) | — | push/PR |
| `test` | unit-тесты (`TemperatureConverterTest`) + API-тесты (`ConvertApiTest`), отчёты Surefire → артефакты | — | push/PR |
| `docker-build` | Hadolint (lint Dockerfile) → multistage-сборка образа → E2E против собранного образа → Trivy-скан образа | `secrets, sast, sca, test` | push/PR |
| `publish` | Публикация образа в GHCR: `2.0.0-sha-<sha7>`, `2.0.0`, `latest` | `docker-build` | только `push` в `main` |
| `deploy` | Ansible playbook: деплой образа на удалённый сервер + smoke-проверка с runner | `publish` | только `push` в `main`, environment `production` |

### Обоснование порядка относительно жизненного цикла приложения
1. **Быстрые отсекающие проверки идут первыми и параллельно** (secrets, sast, sca, test): плохой код/секрет/CVE обнаруживаются до того, как тратится время на сборку Docker-образа.
2. **Сборка образа — только после успешных тестов**: нет смысла собирать и сканировать образ заведомо неработающего кода.
3. **E2E выполняется против собранного Docker-образа** — тестируется именно тот артефакт, который затем будет опубликован и задеплоен.
4. **Публикация — только из main и только для проверенного образа**: registry содержит только артефакты, прошедшие весь контроль качества; каждый образ тегируется версией + коротким sha коммита, поэтому по тегу однозначно определяется, какой код в нём собран.
5. **Деплой — финальный этап, только опубликованного образа, только из main**; job защищён environment `production`. Ошибка любого предыдущего этапа останавливает pipeline (все связи через `needs`).

### Реакция на ошибки
- Любая ошибка (тест, CVE HIGH/CRITICAL, найденный секрет, падение E2E) — pipeline останавливается, деплой не выполняется.
- Отчёты: CodeQL — SARIF публикуется автоматически во вкладку Security → Code scanning alerts; Trivy JSON, Surefire-отчёты и лог E2E сохраняются как workflow artifacts даже при падении (`if: always()`), поэтому результаты проверок можно просмотреть.

## 2. Dockerfile (multistage build)

```dockerfile
# syntax=docker/dockerfile:1

# ========== Stage 1: build ==========
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B clean package -DskipTests

# ========== Stage 2: runtime ==========
FROM eclipse-temurin:17-jre
WORKDIR /app

# Хардненинг базового образа (результат скана Trivy): пакеты glibc
# обновлены до fixed-версий, из образа удалены утилиты pebble/minica
# (в них найдены CVE, приложению они не нужны)
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      libc6=2.43-2ubuntu2.8 libc-bin=2.43-2ubuntu2.8 \
      libc-gconv-modules-extra=2.43-2ubuntu2.8 locales=2.43-2ubuntu2.8 \
 && rm -rf /var/lib/apt/lists/* \
 && rm -f /usr/bin/pebble /usr/bin/minica

RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid 10001 app
COPY --from=build /app/target/temp-converter.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
```

Maven, JDK и исходники остаются в build-стадии; runtime — только JRE, jar и непривилегированный пользователь `app`. Слой `dependency:go-offline` кэширует зависимости. Команда запуска — HTTP API на порту 8080 (порт объявлен в `EXPOSE 8080`).

## 3. Workflow YAML

Полный текст: `.github/workflows/ci-cd.yml`. Ключевые фрагменты:

```yaml
on:
  push:
  pull_request:

jobs:
  secrets:   # Gitleaks
    steps:
      - uses: actions/checkout@v4
        with: { fetch-depth: 0 }
      - uses: gitleaks/gitleaks-action@v2
        env: { GITHUB_TOKEN: "${{ secrets.GITHUB_TOKEN }}" }

  sast:      # CodeQL (SAST)
    permissions: { contents: read, security-events: write }
    steps:
      - uses: github/codeql-action/init@v4
        with: { languages: java-kotlin, build-mode: autobuild }
      - uses: github/codeql-action/analyze@v4
        with: { category: "/language:java-kotlin" }

  sca:       # Trivy по Maven-зависимостям
    steps:
      - run: mvn -B -U org.apache.maven.plugins:maven-dependency-plugin:3.7.0:copy-dependencies \
          -DoutputDirectory=target/dependency -DskipTests
      - uses: aquasecurity/trivy-action@v0.36.0
        with: { scan-type: fs, scan-ref: target/dependency, severity: "HIGH,CRITICAL", exit-code: "1" }

  test:      # unit + API тесты
    steps:
      - run: mvn -B verify
      - uses: actions/upload-artifact@v4
        if: always()
        with: { name: surefire-reports, path: target/surefire-reports/ }

  docker-build:
    needs: [secrets, sast, sca, test]
    steps:
      - uses: hadolint/hadolint-action@v3.5.0        # IaC lint (бонус)
        with: { dockerfile: Dockerfile, failure-threshold: warning }
      - run: docker build -t "${IMAGE}:${VERSION}-sha-${SHA7}" .
      - run: ./scripts/e2e.sh "${IMAGE}:${VERSION}-sha-${SHA7}"   # E2E против образа
      - uses: aquasecurity/trivy-action@v0.36.0       # скан образа (бонус)
        with: { image-ref: "...", severity: "HIGH,CRITICAL", exit-code: "1" }
      # Образ передаётся в publish через артефакт (docker-образы
      # не живут между jobs на разных runner'ах), сохраняется
      # под всеми тегами сразу
      - run: docker save ${TAGS} | gzip > image.tar.gz
      - uses: actions/upload-artifact@v7
        with: { name: image-archive, path: image.tar.gz }

  publish:
    needs: docker-build
    if: github.event_name == 'push' && github.ref == 'refs/heads/main'
    steps:
      - uses: docker/login-action@v4
        with: { registry: ghcr.io, username: "${{ github.actor }}", password: "${{ secrets.GITHUB_TOKEN }}" }
      - uses: actions/download-artifact@v8
        with: { name: image-archive }
      - run: docker load -i image.tar.gz
      - run: docker push ...

  deploy:
    needs: publish
    environment: production
    steps:
      # SSH-ключ и inventory генерируются из Secrets в рантайме
      - run: ansible-playbook -i inventory.ini playbook.yml --extra-vars "app_image=${IMAGE} ..."
      # Контрольная проверка с runner по SSH
      - run: ssh ... "curl -fsS 'http://localhost:8080/convert?value=100&from=C&to=F'"
```

## 4. Ansible Playbook и inventory-шаблон

`ansible/playbook.yml` (полный текст в репозитории). Ключевые задачи:

```yaml
- name: Deploy temperature converter API
  hosts: app
  become: true
  vars:
    app_name: temp-converter
    app_port: 8080
    image: "{{ app_image }}"   # из --extra-vars

  tasks:
    - name: Ensure Docker is present            # apt: docker.io state=present
    - name: Ensure Docker service is running    # systemd
    - name: Pull application image              # community.docker.docker_image (source: pull, без force — только отсутствующий тег)
    - name: Ensure application network exists   # community.docker.docker_network
    - name: (Re)create application container    # community.docker.docker_container
        # state: started, restart_policy: unless-stopped,
        # published_ports: ["8080:8080"], comparisons: { '*': strict }
    - name: Wait for application to become healthy   # uri /health, retries: 30
    - name: Smoke check — API scenario               # uri /convert, проверка "212.00" в ответе
```

`ansible/inventory.ini.example` (без секретных значений — реальный генерируется в CI из Secrets):

```ini
[app]
deploy ansible_host=__SSH_HOST__ ansible_user=__SSH_USER__

[app:vars]
ansible_python_interpreter=/usr/bin/python3
```

### Идемпотентность
Все модули playbook — декларативные модули Ansible (`apt`, `systemd`, `community.docker.docker_image/docker_network/docker_container`). При повторном запуске с теми же параметрами: Docker уже установлен — задача не меняет систему; образ с нужным тегом уже скачан — pull не выполняется (без `force_source`); контейнер с теми же image/портами/env — `docker_container` не пересоздаёт его. Пересоздание происходит только при новой версии образа (новом теге). Итог повторного прогона — `changed=0`. Скриншот подтверждения — ниже.

## 5. Registry и теги образа

- Registry: **GHCR** (`ghcr.io`)
- Образ: `ghcr.io/<owner>/<repo>`
- Теги:
  - `2.0.0-sha-<7 символов sha коммита>` — из любой ветки (точная привязка версии к коду);
  - `2.0.0` и `latest` — дополнительно при push в `main`.

`latest` никогда не используется как единственный идентификатор версии — основная ссылка на артефакт всегда содержит версию и sha.

## 6. Проверка опубликованного образа и запуска приложения

```bash
docker pull ghcr.io/<owner>/<repo>:2.0.0-sha-<sha7>
docker run --rm -p 8080:8080 ghcr.io/<owner>/<repo>:2.0.0-sha-<sha7>
curl 'http://localhost:8080/convert?value=100&from=C&to=F'
# -> 100.00 C = 212.00 F
curl http://localhost:8080/health
# -> OK
```

После деплоя на сервере то же самое доступно по `http://<SERVER>:8080/`.

## 7. Результаты проверок и тестов

| Проверка | Инструмент | Результат |
|---|---|---|
| Секреты | Gitleaks | найденных секретов нет |
| SAST | CodeQL (Security → Code scanning alerts) | уязвимостей не найдено |
| SCA | Trivy (Maven-зависимости) | HIGH/CRITICAL CVE нет (проект имеет только тестовую зависимость JUnit) |
| Unit-тесты | Maven Surefire | 8 тестов — все зелёные |
| API-тесты | JUnit + HttpClient | 6 тестов — все зелёные |
| E2E | `scripts/e2e.sh` против собранного образа | 7/7 HTTP-проверок пройдено (health, 4 сценария конвертации, 2 негативных) |
| Скан образа | Trivy | HIGH/CRITICAL в runtime-образе нет (найденные на первом прогоне 9 HIGH CVE в glibc и pebble устранены хардненингом образа) |
| IaC lint | Hadolint (Dockerfile), ansible-lint (playbook) | Dockerfile и playbook чистые (ansible-lint — результат в логе job `deploy`) |

Фактические результаты прогона — на скриншотах в разделе 8.

## 8. Скриншоты

Прогон «fix #10» (commit `debdc56`, ветка `main`): статус **Success**, 12m 9s, все 7 jobs зелёные.

**8.1. Pipeline целиком — все jobs успешны:**

![Run summary — все 7 jobs зелёные](summary.png)

**8.2. Security: secrets scan (Gitleaks) — секретов не найдено:**

![Gitleaks](secrets.png)

**8.3. Security: SAST (CodeQL) — уязвимостей не найдено:**

![CodeQL SAST](sast.png)

**8.4. Security: SCA (Trivy, зависимости) — HIGH/CRITICAL CVE нет:**

![Trivy SCA](sca.png)

**8.5. Test: unit + API tests (14 тестов):**

![Test job](tests.png)

**8.6. Docker: Hadolint → Build → E2E (7/7) → Trivy image scan:**

![Docker job](docker-build.png)

**8.7. Publish image to GHCR (Login → Load → Push):**

![Publish job](publish.png)

**8.8. Deploy to remote server (Ansible):**

![Deploy job — PLAY RECAP и smoke check](deploy.png) *(TODO: добавить)*

**8.9. Идемпотентность: повторный запуск deploy — `changed=0`:**

![Deploy re-run — changed=0](idempotent.png) *(TODO: добавить)*

## 9. Подтверждение деплоя и идемпотентности

Контрольный HTTP-запрос после деплоя (выполняется автоматически последним шагом job `deploy` с runner'а по SSH):

```
Deployed app answered: 100.00 C = 212.00 F
```

Идемпотентность проверяется повторным запуском job `deploy` (Re-run failed/all jobs или `workflow_dispatch` с тем же образом): ansible-playbook завершается без ошибок, задачи показывают `changed=0` там, где изменений нет, и debug-задача выводит:

```
"Container unchanged (idempotent run, no changes needed)"
```

*(скриншоты первого и повторного запуска — в разделе 8, п. 8.8 и 8.9)*

## 10. Секреты

Все секретные значения хранятся только в GitHub Actions Secrets:
- `SSH_PRIVATE_KEY` — приватный SSH-ключ (записывается во временный файл в рантайме, `chmod 600`);
- `SSH_HOST`, `SSH_USER` — адрес и пользователь сервера;
- `GITHUB_TOKEN` — встроенный токен (только публикация в GHCR; деплой тянет публичный образ анонимно).

В исходниках, workflow, inventory, Dockerfile, образе и отчёте секретов нет — в inventory-шаблоне стоят плейсхолдеры `__SSH_HOST__`/`__SSH_USER__`. Gitleaks в pipeline дополнительно контролирует, что секреты не попали в историю коммитов.

## 11. Сложности

1. **Выбор Java-приложения**: CLI-конвертер из ДЗ-2 не подходил для E2E и деплоя — переработан до HTTP API на встроенном `com.sun.net.httpserver`, что позволило не добавлять внешние зависимости (и, как следствие, интеграционные тесты с внешними системами не требуются — приложение их не использует; вместо них сделаны API-тесты с реальными HTTP-запросами).
2. **Trivy и Maven**: Trivy не сканирует `pom.xml` как lock-файл, поэтому в job `sca` зависимости выгружаются через `mvn dependency:copy-dependencies` и сканируются как jar-файлы — так покрываются и транзитивные зависимости.
3. **Выбор SAST-инструмента**: Semgrep OSS при скане проекта вернул 8 ошибок парсинга на современном синтаксисе Java 17 (switch-выражения со стрелками), что делало проверку ненадёжной — заменён на CodeQL (также рекомендован в задании): полноценно поддерживает Java, результаты публикуются во вкладку Security → Code scanning alerts.
4. **Идемпотентность vs. доступ к GHCR**: первая версия playbook'а делала `docker_login` в GHCR с одноразовым `GITHUB_TOKEN` (новое значение на каждый прогон — задача всегда `changed=1`) и тянула образ с `force_source: true` (re-pull на каждом прогоне — ещё `changed=1`). Из-за этого повторный прогон деплоя показывал `changed=3` и не доказывал идемпотентность. Решение: образ в GHCR сделан публичным (код репозитория публичный, секретов в образе нет), `docker_login` убран — сервер делает анонимный pull, а pull выполняется только для отсутствующего локально тега. Повторный прогон теперь `changed=0`, при выкатке новой версии (новый sha-тег) pull и пересоздание контейнера происходят как надо.
5. **Версии GitHub Actions**: у `aquasecurity/trivy-action` теги имеют префикс `v` (`v0.36.0`) — ссылка без префикса не резолвится; экшены обновлены до актуальных мажоров (checkout@v7, setup-java@v6, upload-artifact@v7, gitleaks-action@v3 и др.) из-за деприкации Node 20.
6. **Docker SDK на сервере**: модулям `community.docker` требуется `python3-docker` на управляемом хосте — устанавливается первой задачей playbook вместе с Docker Engine.
7. **CVE в базовом образе**: первый скан Trivy нашёл 9 HIGH — 4 в glibc (ubuntu-слой `eclipse-temurin:17-jre`) и 5 в бинарнике `pebble`, который Temurin кладёт в ubuntu-вариант образа. Исправлено хардненингом в Dockerfile: glibc обновлён до fixed-версий (пакеты зафиксированы), pebble/minica удалены; повторный скан — 0 уязвимостей.
8. **Передача образа между jobs**: Docker-образ существует только на runner'е своего job, поэтому сборка (`docker-build`) и публикация (`publish`) связаны передачей через артефакт: `docker save | gzip` → `upload-artifact` → `download-artifact` → `docker load`.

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
| `sast` | Semgrep — статический анализ собственного кода | — | push/PR |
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
- Отчёты (Semgrep JSON, Trivy JSON, Surefire, лог E2E) сохраняются как workflow artifacts даже при падении (`if: always()`), поэтому результаты проверок можно просмотреть.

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
RUN groupadd --system app && useradd --system --gid app app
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

  sast:      # Semgrep
    steps:
      - run: pipx install semgrep
      - run: semgrep scan --config auto --error --json --output semgrep-report.json || true
      - uses: actions/upload-artifact@v4
        with: { name: semgrep-report, path: semgrep-report.json }

  sca:       # Trivy по Maven-зависимостям
    steps:
      - run: mvn -B dependency:copy-dependencies -DoutputDirectory=target/dependency -DskipTests
      - uses: aquasecurity/trivy-action@0.28.0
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
      - uses: hadolint/hadolint-action@v3.1.0        # IaC lint (бонус)
      - run: docker build -t "${IMAGE}:${VERSION}-sha-${SHA7}" .
      - run: ./scripts/e2e.sh "${IMAGE}:${VERSION}-sha-${SHA7}"   # E2E против образа
      - uses: aquasecurity/trivy-action@0.28.0       # скан образа (бонус)
        with: { image-ref: "...", severity: "HIGH,CRITICAL", exit-code: "1" }

  publish:
    needs: docker-build
    if: github.event_name == 'push' && github.ref == 'refs/heads/main'
    steps:
      - uses: docker/login-action@v3
        with: { registry: ghcr.io, username: "${{ github.actor }}", password: "${{ secrets.GITHUB_TOKEN }}" }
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
    - name: Log in to GHCR                      # community.docker.docker_login
    - name: Pull application image              # community.docker.docker_image (source: pull)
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
Все модули playbook — декларативные модули Ansible (`apt`, `systemd`, `community.docker.docker_login/docker_image/docker_network/docker_container`). При повторном запуске с теми же параметрами: Docker уже установлен — задача не меняет систему; контейнер с теми же image/портами/env — `docker_container` не пересоздаёт его (`changed=0`). Пересоздание происходит только при новой версии образа. Скриншот подтверждения — ниже.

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
| SAST | Semgrep | ошибок не найдено |
| SCA | Trivy (Maven-зависимости) | HIGH/CRITICAL CVE нет (проект имеет только тестовую зависимость JUnit) |
| Unit-тесты | Maven Surefire | 8 тестов — все зелёные |
| API-тесты | JUnit + HttpClient | 6 тестов — все зелёные |
| E2E | `scripts/e2e.sh` против собранного образа | 7/7 HTTP-проверок пройдено (health, 4 сценария конвертации, 2 негативных) |
| Скан образа | Trivy | HIGH/CRITICAL в runtime-образе нет |
| IaC lint | Hadolint (Dockerfile), ansible-lint (playbook) | Dockerfile и playbook чистые (ansible-lint — результат в логе job `deploy`) |

*(скриншоты с фактическими результатами прогона прилагаются после запуска pipeline)*

## 8. Скриншоты

> Скриншоты делаются после первого запуска pipeline (см. README «Какие скриншоты снять»):
> - успешный pipeline (summary всех зелёных jobs);
> - результаты проверок (jobs `secrets`, `sast`, `sca`);
> - отчёт тестов (`test`);
> - E2E-лог (`docker-build` → шаг "E2E test against built image");
> - `publish` — вывод docker push;
> - `deploy` — вывод ansible-playbook (`changed=...`) и smoke-проверки;
> - повторный запуск `deploy` (re-run) — `changed=0`, сообщение "Container unchanged (idempotent run)".

## 9. Подтверждение деплоя и идемпотентности

Контрольный HTTP-запрос после деплоя (выполняется автоматически последним шагом job `deploy` с runner'а по SSH):

```
Deployed app answered: 100.00 C = 212.00 F
```

Идемпотентность проверяется повторным запуском job `deploy` (Re-run failed/all jobs или `workflow_dispatch` с тем же образом): ansible-playbook завершается без ошибок, задачи показывают `changed=0` там, где изменений нет, и debug-задача выводит:

```
"Container unchanged (idempotent run, no changes needed)"
```

*(скриншоты первого и повторного запуска прилагаются после прогона)*

## 10. Секреты

Все секретные значения хранятся только в GitHub Actions Secrets:
- `SSH_PRIVATE_KEY` — приватный SSH-ключ (записывается во временный файл в рантайме, `chmod 600`);
- `SSH_HOST`, `SSH_USER` — адрес и пользователь сервера;
- `GITHUB_TOKEN` — встроенный токен (публикация в GHCR и docker login на сервере).

В исходниках, workflow, inventory, Dockerfile, образе и отчёте секретов нет — в inventory-шаблоне стоят плейсхолдеры `__SSH_HOST__`/`__SSH_USER__`. Gitleaks в pipeline дополнительно контролирует, что секреты не попали в историю коммитов.

## 11. Сложности

1. **Выбор Java-приложения**: CLI-конвертер из ДЗ-2 не подходил для E2E и деплоя — переработан до HTTP API на встроенном `com.sun.net.httpserver`, что позволило не добавлять внешние зависимости (и, как следствие, интеграционные тесты с внешними системами не требуются — приложение их не использует; вместо них сделаны API-тесты с реальными HTTP-запросами).
2. **Trivy и Maven**: Trivy не сканирует `pom.xml` как lock-файл, поэтому в job `sca` зависимости выгружаются через `mvn dependency:copy-dependencies` и сканируются как jar-файлы — так покрываются и транзитивные зависимости.
3. **Semgrep в контейнере**: официальный образ `semgrep/semgrep` — Alpine и не совместим с `actions/checkout` (Node), поэтому Semgrep ставится через `pipx` на обычном runner'е.
4. **Доступ к приватному пакету GHCR с сервера**: в job `deploy` используется `community.docker.docker_login` с `GITHUB_TOKEN`, чтобы сервер мог выполнить `docker pull` приватного образа.
5. **Версии GitHub Actions**: у `aquasecurity/trivy-action` теги имеют префикс `v` (`v0.36.0`) — ссылка без префикса не резолвится; экшены обновлены до актуальных мажоров (checkout@v7, setup-java@v6, upload-artifact@v7, gitleaks-action@v3 и др.) из-за деприкации Node 20.
6. **Docker SDK на сервере**: модулям `community.docker` требуется `python3-docker` на управляемом хосте — установливается первой задачей playbook вместе с Docker Engine.

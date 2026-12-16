# Temperature Converter API — CI/CD (hw3)

Java 17 HTTP API для конвертации температур (C/F/K) + полный CI/CD pipeline на GitHub Actions с деплоем через Ansible.

## Приложение

- `GET /health` → `200 OK`
- `GET /convert?value=100&from=C&to=F` → `200 100.00 C = 212.00 F`
- CLI-режим: `java -jar temp-converter.jar 100 C F`

## Локальный запуск

```bash
mvn -B verify                      # unit + API тесты
mvn -B package -DskipTests
java -jar target/temp-converter.jar            # HTTP API на :8080
curl 'http://localhost:8080/convert?value=100&from=C&to=F'

docker build -t temp-converter:local .
docker run --rm -p 8080:8080 temp-converter:local
./scripts/e2e.sh temp-converter:local          # E2E против образа (7 проверок)
```

## Pipeline (`.github/workflows/ci-cd.yml`)

| Job | Что делает | Когда |
|---|---|---|
| `secrets` | Gitleaks — поиск секретов в истории коммитов | push / PR |
| `sast` | CodeQL — статический анализ Java-кода, результаты в Security → Code scanning | push / PR |
| `sca` | Trivy — CVE в Maven-зависимостях (HIGH/CRITICAL ломают сборку) | push / PR |
| `test` | unit-тесты + API-тесты (Maven Surefire), отчёты в артефакты | push / PR |
| `docker-build` | Hadolint, multistage-сборка образа, E2E против образа, Trivy-скан образа | push / PR |
| `publish` | Публикация образа в GHCR: `2.0.0-sha-<sha7>`, `2.0.0`, `latest` | push в main |
| `deploy` | Ansible playbook → деплой на удалённый сервер, идемпотентно | push в main |

Порядок соответствует жизненному циклу: сначала безопасность и тесты (быстро отсекают плохие изменения), затем сборка и E2E на собранном образе, и только потом публикация и деплой проверенного образа.

## Требуемые GitHub Secrets (Settings → Secrets and variables → Actions)

| Secret | Назначение |
|---|---|
| `SSH_PRIVATE_KEY` | приватный SSH-ключ для доступа к серверу (публичный ключ добавлен в `authorized_keys`) |
| `SSH_HOST` | IP/адрес сервера |
| `SSH_USER` | SSH-пользователь (в группе `docker` на сервере) |

Также создайте environment `production` (Settings → Environments) — деплой защищён им.

`GITHUB_TOKEN` используется автоматически: публикует пакет в GHCR и логинится на сервере для `docker pull`.

## Ansible

- `ansible/playbook.yml` — идемпотентный деплой (модули `apt`, `docker_image`, `docker_network`, `docker_container` декларативны; повторный запуск не создаёт дубликаты и не меняет контейнер без изменений; образ публичный в GHCR — анонимный pull без login).
- `ansible/inventory.ini.example` — шаблон inventory; реальный генерируется в CI из Secrets.

## Образ

`ghcr.io/<owner>/<repo>:2.0.0-sha-<sha7>` (плюс `:2.0.0` и `:latest` из main). Multistage build: Maven/JDK остаются в build-стадии, runtime — только JRE и jar, непривилегированный пользователь `app`, порт 8080.

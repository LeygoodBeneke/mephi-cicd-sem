# syntax=docker/dockerfile:1

# ========== Stage 1: build ==========
# Сборка Java-приложения: Maven + JDK 17 в одном образе.
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /app

# Сначала только pom.xml — кэшируются зависимости Maven,
# если исходники изменились, а pom нет, слой с зависимостями не пересобирается.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

# Сборка (юнит-тесты запускаются отдельно в CI, здесь -DskipTests)
COPY src ./src
RUN mvn -B clean package -DskipTests

# ========== Stage 2: runtime ==========
# Только JRE: без исходников, Maven и инструментов сборки.
FROM eclipse-temurin:17-jre

WORKDIR /app

# Хардненинг базового образа (результат скана Trivy):
# - обновляем пакеты glibc до версий с исправленными CVE (HIGH);
# - удаляем pebble/minica — утилиты, которые Temurin кладёт в ubuntu-вариант образа,
#   приложению они не нужны, но содержат уязвимости.
# Версии пакетов зафиксированы (hadolint DL3008).
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      libc6=2.43-2ubuntu2.8 \
      libc-bin=2.43-2ubuntu2.8 \
      libc-gconv-modules-extra=2.43-2ubuntu2.8 \
      locales=2.43-2ubuntu2.8 \
 && rm -rf /var/lib/apt/lists/* \
 && rm -f /usr/bin/pebble /usr/bin/minica

# Непривилегированный пользователь для запуска приложения
# (числовые UID/GID — иначе не резолвятся на некоторых хостах, см. DL3066)
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid 10001 app

# В runtime попадает только собранный jar
COPY --from=build /app/target/temp-converter.jar app.jar

USER app

EXPOSE 8080

# Без аргументов приложение работает в режиме HTTP API на порту 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

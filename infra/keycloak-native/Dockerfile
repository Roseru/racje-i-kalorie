FROM gradle:8.11.1-jdk21 AS provider
WORKDIR /workspace
COPY --chown=gradle:gradle build.gradle.kts settings.gradle.kts ./
COPY --chown=gradle:gradle src ./src
RUN gradle --no-daemon jar

FROM quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43 AS server
ENV KC_DB=postgres KC_HEALTH_ENABLED=true
COPY --from=provider --chown=keycloak:keycloak /workspace/build/libs/calorie-keycloak-native.jar /opt/keycloak/providers/
COPY --chown=keycloak:keycloak realm.json /opt/keycloak/data/import/kalorie-realm.json
RUN /opt/keycloak/bin/kc.sh build --spi-login--provider-default=calorie-native

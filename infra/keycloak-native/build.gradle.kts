plugins { java }

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }

dependencies {
    compileOnly("org.keycloak:keycloak-services:26.8.2")
}

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }

plugins {
    java
    id("org.springframework.boot") version "4.1.1"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "dev.nadir"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

val springAiVersion = providers.gradleProperty("springAiVersion").get()

dependencyManagement {
    imports {
        mavenBom("org.springframework.ai:spring-ai-bom:$springAiVersion")
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // Model providers. Only one is active at a time, selected by Spring profile.
    implementation("org.springframework.ai:spring-ai-starter-model-ollama")
    implementation("org.springframework.ai:spring-ai-starter-model-bedrock-converse")

    // We talk to pgvector through plain JDBC rather than Spring AI's VectorStore.
    // Reason: hybrid retrieval needs hand-written SQL that joins dense and lexical
    // results. The VectorStore abstraction only exposes similarity search, so using
    // it would hide exactly the part of this project that is worth understanding.
    runtimeOnly("org.postgresql:postgresql")

    // spring-boot-starter-flyway, not a bare flyway-core. Spring Boot 4 moved
    // autoconfiguration into per-technology modules: with only flyway-core on the
    // classpath Flyway is present but never wired, so migrations silently do not run
    // and the application starts cleanly against an empty schema.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")

    // Markdown parsing for the ingestion pipeline.
    implementation("org.commonmark:commonmark:0.30.0")
    implementation("org.commonmark:commonmark-ext-yaml-front-matter:0.30.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.30.0")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// Placeholder for the evaluation harness entry point (Day 7).
// Implemented as a Gradle task so CI can call it directly:  ./gradlew evalReport
tasks.register<JavaExec>("evalReport") {
    group = "verification"
    description = "Run the retrieval evaluation harness and write eval/report.md"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "dev.nadir.opsrag.eval.EvalRunner"
    // Not wired up yet — see docs/DESIGN.md §10.
    enabled = false
}

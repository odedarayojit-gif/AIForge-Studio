
plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "com.aiforge"
version = "1.0.0"

repositories {
    mavenCentral()

    intellijPlatform {
        defaultRepositories()
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    intellijPlatform {
        intellijIdea("2025.3")
    }

    testImplementation(platform("org.junit:junit-bom:5.10.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

intellijPlatform {
    pluginConfiguration {
        id = "com.aiforge.intellij.connector"
        name = "AIForge Context Connector"
        version = project.version.toString()

        description = """
            Connects IntelliJ IDEA editor and project context
            with AIForge Studio Voice Assistant.
        """.trimIndent()

        ideaVersion {
            sinceBuild = "253"
            untilBuild = "253.*"
        }

        vendor {
            name = "AIForge Studio"
        }
    }
}

tasks.test {
    useJUnitPlatform()
}

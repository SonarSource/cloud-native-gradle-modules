/*
 * SonarSource Cloud Native Gradle Modules
 * Copyright (C) SonarSource Sàrl
 * mailto:info AT sonarsource DOT com
 *
 * You can redistribute and/or modify this program under the terms of
 * the Sonar Source-Available License Version 1, as published by SonarSource Sàrl.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the Sonar Source-Available License for more details.
 *
 * You should have received a copy of the Sonar Source-Available License
 * along with this program; if not, see https://sonarsource.com/license/ssal/
 */
package org.sonarsource.cloudnative.gradle

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.jar.JarFile
import java.util.jar.JarInputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.assertj.core.api.Assertions.assertThat
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Builds a sample plugin with `org.sonarsource.cloud-native.sonar-plugin-zip`, with the configuration cache.
 */
class SonarPluginZipPluginTest {
    @TempDir
    lateinit var projectDir: File

    private val zip get() = projectDir.resolve("build/distributions/sample-plugin-zip-1.2.3.zip")

    @BeforeEach
    fun createSampleProject() {
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"sample-plugin\"\n")
        writeFile("src/main/resources/org/example/rules.json", "{}")
        writeFile("src/main/resources/binaries/tool-linux-amd64", "linux binary")
        writeFile("src/main/resources/binaries/tool-darwin-arm64", "darwin binary")
        writeFile("zip-resources/tool/tool-linux-amd64.tar.gz", "linux archive")
        writeFile("zip-resources/tool/README.txt", "readme")
    }

    @Test
    fun `builds the ZIP with the JAR without its excluded entries and the resources`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                excludeFromJar.add("binaries/**")
                resources {
                    from("zip-resources") {
                        filesMatching("**/*.tar.gz") {
                            permissions { unix("rwxr-xr-x") }
                        }
                    }
                }
            }
            """
        )

        val result = gradle("assemble")

        assertThat(result.task(":pluginZip")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(zipEntryNames(zip)).containsExactlyInAnyOrder(
            "plugin/",
            "plugin/sample-plugin-zip-1.2.3.jar",
            "resources/",
            "resources/tool/",
            "resources/tool/README.txt",
            "resources/tool/tool-linux-amd64.tar.gz"
        )
        val jar = zipEntryBytes(zip, "plugin/sample-plugin-zip-1.2.3.jar")
        val jarEntries = jarEntryNames(jar)
        // As in a JAR built by a `Jar` task; `JarInputStream` skips the directory to find the manifest
        assertThat(jarEntries.take(2)).containsExactly("META-INF/", JarFile.MANIFEST_NAME)
        assertThat(JarInputStream(jar.inputStream()).use { it.manifest.mainAttributes.getValue("Plugin-Key") }).isEqualTo("sample")
        assertThat(jarEntries).contains("org/example/rules.json").noneMatch { it.startsWith("binaries/") }
        val originalJar = projectDir.resolve("build/libs/sample-plugin-1.2.3.jar")
        assertThat(jarEntryBytes(jar, JarFile.MANIFEST_NAME)).isEqualTo(jarEntryBytes(originalJar.readBytes(), JarFile.MANIFEST_NAME))
        assertThat(jarEntryNames(originalJar.readBytes())).contains("binaries/tool-linux-amd64")
        assertThat(posixPermissions(zip, "resources/tool/tool-linux-amd64.tar.gz")).isEqualTo("rwxr-xr-x")
        assertThat(posixPermissions(zip, "resources/tool/README.txt")).isEqualTo("rw-r--r--")
    }

    @Test
    fun `excludes the entries configured after the tasks are created`() {
        writeBuildScript(
            """
            // Creates and configures the tasks before `sonarPluginZip {}`, as another plugin or an IDE sync can do
            tasks.withType<Zip>().all { }
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                excludeFromJar.add("binaries/**")
            }
            """
        )

        gradle("pluginZip")

        val jarEntries = jarEntryNames(zipEntryBytes(zip, "plugin/sample-plugin-zip-1.2.3.jar"))
        assertThat(jarEntries.take(2)).containsExactly("META-INF/", JarFile.MANIFEST_NAME)
        assertThat(jarEntries).contains("org/example/rules.json").noneMatch { it.startsWith("binaries/") }
    }

    @Test
    fun `packs the plugin JAR unchanged when nothing is excluded`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
            }
            """
        )

        val result = gradle("pluginZip")

        assertThat(result.task(":pluginZipJar")).isNull()
        assertThat(zipEntryNames(zip)).containsExactlyInAnyOrder("plugin/", "plugin/sample-plugin-zip-1.2.3.jar")
        assertThat(zipEntryBytes(zip, "plugin/sample-plugin-zip-1.2.3.jar"))
            .isEqualTo(projectDir.resolve("build/libs/sample-plugin-1.2.3.jar").readBytes())
    }

    @Test
    fun `packs the shadow JAR by default`() {
        writeBuildScript(
            """
            tasks.shadowJar {
                manifest { attributes("Plugin-Key" to "sample") }
            }
            """,
            plugins = "id(\"com.gradleup.shadow\")"
        )

        gradle("pluginZip")

        assertThat(zipEntryBytes(zip, "plugin/sample-plugin-zip-1.2.3.jar"))
            .isEqualTo(projectDir.resolve("build/libs/sample-plugin-1.2.3-all.jar").readBytes())
    }

    @Test
    fun `builds the same ZIP again`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                excludeFromJar.add("binaries/**")
                resources { from("zip-resources") }
            }
            """
        )
        gradle("pluginZip")
        val firstZip = zip.readBytes()

        projectDir.resolve("build").deleteRecursively()
        gradle("pluginZip")

        assertThat(zip.readBytes()).isEqualTo(firstZip)
    }

    @Test
    fun `warns about resources that the JAR also holds`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                resources { from("src/main/resources") { include("org/**") } }
            }
            """
        )

        val result = gradle("pluginZip")

        assertThat(result.output).contains(
            "holds these files both in plugin/sample-plugin-zip-1.2.3.jar and under resources/: org/example/rules.json"
        )
    }

    @Test
    fun `fails on resources that the JAR also holds when configured`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                failOnDuplicatedResources = true
                resources { from("src/main/resources") { include("org/**") } }
            }
            """
        )

        val result = gradleAndFail("pluginZip")

        assertThat(result.output).contains("and under resources/: org/example/rules.json")
    }

    @Test
    fun `fails when the plugin JAR has no Plugin-Key`() {
        writeBuildScript(
            """
            tasks.jar {
                manifest { attributes.remove("Plugin-Key") }
            }
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
            }
            """
        )

        val result = gradleAndFail("pluginZip")

        assertThat(result.output).contains("!/plugin/sample-plugin-zip-1.2.3.jar has no Plugin-Key in its manifest")
    }

    @Test
    fun `fails when the ZIP or its JAR exceeds the size limits`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                excludeFromJar.add("binaries/**")
                jarSize { max = 10L }
            }
            """
        )

        val result = gradleAndFail("pluginZip")

        assertThat(result.output).contains("sample-plugin-zip-1.2.3.jar size (").contains("too large. Max is 10")
    }

    @Test
    fun `publishes the ZIP with its own artifactId`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
            }
            publishing {
                repositories {
                    maven {
                        name = "test"
                        url = uri(layout.buildDirectory.dir("repo"))
                    }
                }
            }
            """,
            plugins = "`maven-publish`"
        )

        gradle("publishPluginZipPublicationToTestRepository")

        val publicationDir = projectDir.resolve("build/repo/org/example/sample-plugin-zip/1.2.3")
        assertThat(publicationDir.resolve("sample-plugin-zip-1.2.3.zip").readBytes()).isEqualTo(zip.readBytes())
        assertThat(publicationDir.resolve("sample-plugin-zip-1.2.3.pom").readText())
            .contains("<artifactId>sample-plugin-zip</artifactId>")
            .contains("<packaging>zip</packaging>")
    }

    @Test
    fun `names the ZIP after the configured artifactId`() {
        writeBuildScript(
            """
            sonarPluginZip {
                pluginJar = tasks.jar.flatMap { it.archiveFile }
                artifactId = "sonar-sample-plugin-zip"
            }
            """
        )

        gradle("pluginZip")

        val customZip = projectDir.resolve("build/distributions/sonar-sample-plugin-zip-1.2.3.zip")
        assertThat(zipEntryNames(customZip)).contains("plugin/sonar-sample-plugin-zip-1.2.3.jar")
    }

    private fun writeBuildScript(
        configuration: String,
        plugins: String = "",
    ) {
        projectDir.resolve("build.gradle.kts").writeText(
            """
            |plugins {
            |    java
            |    $plugins
            |    id("org.sonarsource.cloud-native.sonar-plugin-zip")
            |}
            |
            |group = "org.example"
            |version = "1.2.3"
            |
            |tasks.jar {
            |    manifest { attributes("Plugin-Key" to "sample") }
            |}
            |
            |${configuration.trimIndent()}
            |
            """.trimMargin()
        )
    }

    private fun writeFile(
        path: String,
        content: String,
    ) {
        projectDir.resolve(path).apply { parentFile.mkdirs() }.writeText(content)
    }

    private fun runner(task: String) =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(task, "--configuration-cache", "--stacktrace")

    private fun gradle(task: String): BuildResult = runner(task).build()

    private fun gradleAndFail(task: String): BuildResult = runner(task).buildAndFail()

    private fun zipEntryNames(file: File): List<String> =
        ZipFile(file).use { zipFile ->
            zipFile.entries().asSequence().map { it.name }.toList()
        }

    private fun zipEntryBytes(
        file: File,
        name: String,
    ): ByteArray = ZipFile(file).use { zipFile -> zipFile.getInputStream(zipFile.getEntry(name)).use { it.readBytes() } }

    /** The entry names of a JAR, in their order in the JAR. */
    private fun jarEntryNames(jar: ByteArray): List<String> =
        ZipInputStream(jar.inputStream()).use { input ->
            generateSequence { input.nextEntry }.map { it.name }.toList()
        }

    private fun jarEntryBytes(
        jar: ByteArray,
        name: String,
    ): ByteArray =
        ZipInputStream(jar.inputStream()).use { input ->
            generateSequence { input.nextEntry }.first { it.name == name }
            input.readBytes()
        }

    private fun posixPermissions(
        file: File,
        name: String,
    ): String =
        FileSystems.newFileSystem(file.toPath(), mapOf("enablePosixFileAttributes" to "true")).use { zipFileSystem ->
            PosixFilePermissions.toString(Files.getPosixFilePermissions(zipFileSystem.getPath(name)))
        }
}

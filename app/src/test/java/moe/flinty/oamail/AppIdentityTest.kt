package moe.flinty.oamail

import java.io.File
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIdentityTest {
    @Test
    fun buildConfigMatchesConfiguredIdentity() {
        val expectedApplicationId = if (BuildConfig.DEBUG) {
            "moe.flinty.oamail.debug"
        } else {
            "moe.flinty.oamail"
        }
        val versionFile = locateVersionPropertiesFile()
        val versionProperties = Properties().apply {
            versionFile.reader(Charsets.UTF_8).use(::load)
        }
        val expectedVersionName = versionProperties.getProperty("VERSION_NAME")
            ?.takeIf { it.isNotBlank() }
            ?: error("Missing or blank VERSION_NAME in ${versionFile.path}")
        val expectedVersionCodeRaw = versionProperties.getProperty("VERSION_CODE")
            ?.takeIf { it.isNotBlank() }
            ?: error("Missing or blank VERSION_CODE in ${versionFile.path}")
        val expectedVersionCode = expectedVersionCodeRaw.toIntOrNull()
            ?: error("Invalid VERSION_CODE '$expectedVersionCodeRaw' in ${versionFile.path}")

        assertEquals(expectedApplicationId, BuildConfig.APPLICATION_ID)
        assertEquals(expectedVersionName, BuildConfig.VERSION_NAME)
        assertTrue(
            "BuildConfig.VERSION_NAME '${BuildConfig.VERSION_NAME}' must match SemVer",
            SEMVER_REGEX.matches(BuildConfig.VERSION_NAME),
        )
        assertEquals(expectedVersionCode, BuildConfig.VERSION_CODE)
        assertTrue(
            "BuildConfig.VERSION_CODE (${BuildConfig.VERSION_CODE}) must be >= 1",
            BuildConfig.VERSION_CODE >= 1,
        )
    }

    private fun locateVersionPropertiesFile(): File {
        val workingDir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val candidates = listOf(
            File(workingDir, "version.properties"),
            File(workingDir, "../version.properties"),
        ).map(File::normalize)
        return candidates.firstOrNull(File::isFile)
            ?: error(
                "Unable to locate repository-root version.properties from working directory " +
                    "'${workingDir.path}'. Checked: ${candidates.joinToString { it.path }}"
            )
    }

    private companion object {
        val SEMVER_REGEX = Regex("""^\d+\.\d+\.\d+(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$""")
    }
}

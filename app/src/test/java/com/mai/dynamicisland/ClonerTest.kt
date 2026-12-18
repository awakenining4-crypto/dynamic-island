package com.mai.dynamicisland

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class ClonerTest {

    @Test
    fun cloneNamingAndMultiCopyNumbering() {
        assertEquals("com.example.app.cl2", ApkCloner.clonePackageName("com.example.app", 2))
        assertEquals("com.example.app.cl3", ApkCloner.clonePackageName("com.example.app", 3))
        assertEquals("com.example.app.cl10", ApkCloner.clonePackageName("com.example.app", 10))

        val installed = setOf("com.example.app", "com.example.app.cl2", "com.example.app.cl3")
        assertEquals(4, ApkCloner.nextFreeCloneNumber("com.example.app", installed))
        assertEquals(2, ApkCloner.countClonesOf("com.example.app", installed))

        val withGap = setOf("com.example.app", "com.example.app.cl3")
        assertEquals(2, ApkCloner.nextFreeCloneNumber("com.example.app", withGap))

        assertTrue(ApkCloner.isClonePackage("com.example.app.cl2"))
        assertTrue(ApkCloner.isClonePackage("com.example.app.cl15"))
        assertFalse(ApkCloner.isClonePackage("com.example.app"))
        assertFalse(ApkCloner.isClonePackage("com.example.app.cl1"))
    }

    @Test
    fun classExpansionAndScopedRename() {
        assertEquals("com.foo.bar.MainActivity", AxmlEditor.expandClassName(".MainActivity", "com.foo.bar"))
        assertEquals("com.foo.bar.MainActivity", AxmlEditor.expandClassName("MainActivity", "com.foo.bar"))
        assertEquals("com.other.CustomActivity", AxmlEditor.expandClassName("com.other.CustomActivity", "com.foo.bar"))

        assertEquals(
            "com.foo.bar.cl2.files",
            AxmlEditor.renameScoped("com.foo.bar.files", "com.foo.bar", "com.foo.bar.cl2", 2)
        )
        assertEquals(
            "com.foo.bar.cl3.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            AxmlEditor.renameScoped(
                "com.foo.bar.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
                "com.foo.bar",
                "com.foo.bar.cl3",
                3
            )
        )
        assertEquals(
            "com.thirdparty.provider.cl2",
            AxmlEditor.renameScoped("com.thirdparty.provider", "com.foo.bar", "com.foo.bar.cl2", 2)
        )
    }

    @Test
    fun localSignerGeneratesAndPersistsValidCert() {
        val dir = File(System.getProperty("java.io.tmpdir"), "di_cloner_key_test_" + System.nanoTime())
        try {
            val id1 = LocalSigner.getOrCreateIdentity(dir)
            assertEquals("RSA", id1.privateKey.algorithm)
            assertTrue(id1.certificate.subjectX500Principal.name.contains("Dynamic Island Cloner"))
            id1.certificate.verify(id1.certificate.publicKey)

            val id2 = LocalSigner.getOrCreateIdentity(dir)
            assertArrayEquals(id1.certificate.encoded, id2.certificate.encoded)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun endToEndCloneRealApkAndVerifyWithSdkTools() {
        val candidates = listOf(
            File("build/outputs/apk/debug/app-debug.apk"),
            File("app/build/outputs/apk/debug/app-debug.apk"),
            File("build/outputs/apk/release/app-release.apk"),
            File("app/build/outputs/apk/release/app-release.apk")
        )
        val inputApk = candidates.firstOrNull { it.exists() }
        assertNotNull("Expected compiled APK for end-to-end cloner verification", inputApk)

        val buildTools = File("/home/box/sdk/android-sdk/build-tools/36.0.0")
        val aapt2 = File(buildTools, "aapt2")
        val apksigner = File(buildTools, "apksigner")
        val zipalign = File(buildTools, "zipalign")

        val workDir = File(System.getProperty("java.io.tmpdir"), "di_clone_e2e_" + System.nanoTime()).apply { mkdirs() }
        try {
            val signer = LocalSigner.getOrCreateIdentity(File(workDir, "keys"))
            for (copyNum in listOf(2, 3)) {
                val clonePkg = ApkCloner.clonePackageName("com.mai.dynamicisland", copyNum)
                val cloneLabel = "Dynamic Island " + copyNum
                val outApk = File(workDir, "clone_" + copyNum + ".apk")

                ApkCloner.cloneApkFile(
                    inputApk = inputApk!!,
                    outputApk = outApk,
                    origPkg = "com.mai.dynamicisland",
                    clonePkg = clonePkg,
                    cloneNum = copyNum,
                    cloneLabel = cloneLabel,
                    isSplit = false,
                    signer = signer
                )
                assertTrue("Cloned APK must exist", outApk.exists() && outApk.length() > 100_000)

                ZipFile(outApk).use { zf ->
                    val arsc = zf.getEntry("resources.arsc")
                    assertNotNull("resources.arsc must exist", arsc)
                    assertEquals("resources.arsc must be STORED (uncompressed)", ZipEntry.STORED, arsc.method)

                    val mfBytes = zf.getInputStream(zf.getEntry("AndroidManifest.xml")).use { it.readBytes() }
                    assertEquals(clonePkg, AxmlEditor.readPackageName(mfBytes))
                }

                if (aapt2.exists() && apksigner.exists()) {
                    val badging = runCmd(aapt2.absolutePath, "dump", "badging", outApk.absolutePath)
                    assertTrue("Badging must have clone package " + clonePkg, badging.contains("package: name='" + clonePkg + "'"))
                    assertTrue("Badging must have clone label " + cloneLabel, badging.contains("application-label:'" + cloneLabel + "'"))

                    val xmlTree = runCmd(aapt2.absolutePath, "dump", "xmltree", outApk.absolutePath, "--file", "AndroidManifest.xml")
                    assertTrue("MainActivity must be expanded", xmlTree.contains("com.mai.dynamicisland.MainActivity"))
                    assertTrue("Provider authority must be renamed", xmlTree.contains(clonePkg + ".files"))
                    assertFalse("Old provider authority must not remain", xmlTree.contains("\"com.mai.dynamicisland.files\""))
                    if (xmlTree.contains("DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")) {
                        assertTrue(
                            "DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION must be renamed",
                            xmlTree.contains(clonePkg + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
                        )
                        assertFalse(
                            "Old DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION must not remain",
                            xmlTree.contains("\"com.mai.dynamicisland.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION\"")
                        )
                    }

                    val verify = runCmd(apksigner.absolutePath, "verify", "--verbose", outApk.absolutePath)
                    assertTrue("apksigner must verify: " + verify, verify.contains("Verifies"))
                    assertTrue("v1 scheme must be true: " + verify, verify.contains("Verified using v1 scheme (JAR signing): true"))
                    assertTrue("v2 scheme must be true: " + verify, verify.contains("Verified using v2 scheme (APK Signature Scheme v2): true"))

                    if (zipalign.exists()) {
                        val za = runCmd(zipalign.absolutePath, "-c", "4", outApk.absolutePath)
                        assertNotNull(za)
                    }
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun runCmd(vararg args: String): String {
        val pb = ProcessBuilder(*args).redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        val code = p.waitFor()
        if (code != 0) fail("Command failed (" + code + "): " + args.joinToString(" ") + "\n" + out)
        return out
    }
}

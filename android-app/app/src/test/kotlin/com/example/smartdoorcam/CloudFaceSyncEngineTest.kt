package com.example.smartdoorcam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CloudFaceSyncEngineTest {

    private fun sampleEmbedding(seed: Float): FloatArray =
        FloatArray(128) { i -> ((i + 1) * 0.001f + seed) }

    @Test
    fun encryptAndDecryptFacesVault_twoFactorFamilyKey_roundTripsEmbeddingsThumbnailsAndTombstones() {
        val familyKey = FcmPrivacyEngine.generateFamilySecretKey()
        val passphrase = "FamilySecret#2026"
        val thumbBytes = ByteArray(18_432) { i -> ((i * 37 + 13) and 0xFF).toByte() }
        val thumbB64 = Base64.getEncoder().encodeToString(thumbBytes)

        val face1 = LocalFaceRecord(
            id = "face_khalil_1",
            name = "خليل القريشي",
            role = "عائلة",
            createdAt = "2026-12-10T10:00:00",
            updatedAt = 1_765_400_000_000L,
            deleted = false,
            imageFile = "face_khalil_1.jpg",
            embedding = sampleEmbedding(0.10f),
            extraEmbeddings = listOf(sampleEmbedding(0.20f), sampleEmbedding(0.30f)),
            sampleQualities = listOf(88.5f, 79.2f, 91.0f)
        )
        val faceDeleted = LocalFaceRecord(
            id = "face_old_guest_2",
            name = "",
            role = "ضيف",
            createdAt = "2026-12-01T08:00:00",
            updatedAt = 1_765_400_100_000L,
            deleted = true,
            imageFile = "face_old_guest_2.jpg",
            embedding = null
        )

        val (ok, wire) = CloudFaceSyncEngine.encryptFacesVaultPure(
            records = listOf(face1, faceDeleted),
            passphrase = passphrase,
            familyKey32 = familyKey,
            imageB64Provider = { rec -> if (rec.id == face1.id) thumbB64 else null }
        )
        assertTrue("Expected encryption success, got: $wire", ok)
        assertTrue(wire.startsWith(CloudFaceSyncEngine.WIRE_PREFIX))
        // Zero-Knowledge: ciphertext must NEVER expose visitor names, roles, or thumbnail bytes
        assertFalse(wire.contains("خليل"))
        assertFalse(wire.contains("face_khalil_1"))
        assertFalse(wire.contains(thumbB64.take(32)))

        val dec = CloudFaceSyncEngine.decryptFacesVaultPure(
            wireSdcfs = wire,
            passphrase = passphrase,
            familyKey32 = familyKey
        )
        assertTrue("Expected decryption success, got: ${dec.errorMessage}", dec.ok)
        assertEquals(2, dec.payloads.size)

        val decFace1 = dec.payloads.first { it.record.id == face1.id }
        assertEquals("خليل القريشي", decFace1.record.name)
        assertEquals("عائلة", decFace1.record.role)
        assertFalse(decFace1.record.deleted)
        assertNotNull(decFace1.record.embedding)
        assertEquals(128, decFace1.record.embedding!!.size)
        assertEquals(2, decFace1.record.extraEmbeddings.size)
        assertEquals(3, decFace1.record.sampleQualities.size)
        assertEquals(thumbB64, decFace1.imageB64)
        assertArrayEquals(thumbBytes, Base64.getDecoder().decode(decFace1.imageB64))

        val decDeleted = dec.payloads.first { it.record.id == faceDeleted.id }
        assertTrue(decDeleted.record.deleted)
        assertEquals(faceDeleted.updatedAt, decDeleted.record.updatedAt)
    }

    @Test
    fun zeroKnowledgeGuarantee_wrongPassphraseOrWrongFamilyKeyOrTamper_failsAuthentication() {
        val familyKey = ByteArray(32) { i -> (i + 7).toByte() }
        val wrongFamilyKey = ByteArray(32) { i -> (i + 99).toByte() }
        val rec = LocalFaceRecord(
            id = "f_zk_1",
            name = "أحمد",
            role = "عائلة",
            createdAt = "2026-12-11T00:00:00",
            updatedAt = 1_765_410_000_000L,
            deleted = false,
            imageFile = "",
            embedding = sampleEmbedding(0.15f)
        )

        val (ok, wire) = CloudFaceSyncEngine.encryptFacesVaultPure(
            records = listOf(rec),
            passphrase = "CorrectLocalPass99",
            familyKey32 = familyKey
        )
        assertTrue(ok)

        // Even with the exact Cloudflare-accessible familyKey, wrong local passphrase MUST fail!
        val wrongPass = CloudFaceSyncEngine.decryptFacesVaultPure(wire, "WrongLocalPass99", familyKey)
        assertFalse(wrongPass.ok)

        // Even with exact passphrase, wrong or missing familyKey MUST fail!
        val wrongKey = CloudFaceSyncEngine.decryptFacesVaultPure(wire, "CorrectLocalPass99", wrongFamilyKey)
        assertFalse(wrongKey.ok)
        val missingKey = CloudFaceSyncEngine.decryptFacesVaultPure(wire, "CorrectLocalPass99", null)
        assertFalse(missingKey.ok)

        // Tampering with ciphertext body MUST fail GCM tag check!
        val raw = Base64.getDecoder().decode(wire.removePrefix(CloudFaceSyncEngine.WIRE_PREFIX))
        val tamperedBody = raw.copyOf().also { it[it.lastIndex - 2] = (it[it.lastIndex - 2].toInt() xor 0xFF).toByte() }
        val bodyRes = CloudFaceSyncEngine.decryptFacesVaultPure(
            CloudFaceSyncEngine.WIRE_PREFIX + Base64.getEncoder().encodeToString(tamperedBody),
            "CorrectLocalPass99",
            familyKey
        )
        assertFalse(bodyRes.ok)

        // Downgrading keyMode header byte (0x01 -> 0x02) MUST fail AAD binding!
        val tamperedHeader = raw.copyOf().also { it[0] = CloudFaceSyncEngine.KEY_MODE_PBKDF2_HKDF_PASS_ONLY }
        val hdrRes = CloudFaceSyncEngine.decryptFacesVaultPure(
            CloudFaceSyncEngine.WIRE_PREFIX + Base64.getEncoder().encodeToString(tamperedHeader),
            "CorrectLocalPass99",
            null
        )
        assertFalse(hdrRes.ok)
    }

    @Test
    fun passphraseNormalization_arabicIndicAndPersianDigitsMatchAscii_andShortRejected() {
        assertFalse(CloudFaceSyncEngine.isValidPassphrase("12345"))
        assertTrue(CloudFaceSyncEngine.isValidPassphrase("١٢٣٤٥٦"))
        assertEquals("home-123456", CloudFaceSyncEngine.normalizePassphrase("  home-١٢٣٤٥٦  "))
        assertEquals("home-123456", CloudFaceSyncEngine.normalizePassphrase("home-۱۲۳۴۵۶"))

        val tagAscii = CloudFaceSyncEngine.passphraseCheckTag("home-123456")
        val tagArabic = CloudFaceSyncEngine.passphraseCheckTag("home-١٢٣٤٥٦")
        val tagPersian = CloudFaceSyncEngine.passphraseCheckTag("home-۱۲۳۴۵۶")
        assertEquals(6, tagAscii.length)
        assertEquals(tagAscii, tagArabic)
        assertEquals(tagAscii, tagPersian)
        assertNotEquals(tagAscii, CloudFaceSyncEngine.passphraseCheckTag("home-123457"))

        val key = FcmPrivacyEngine.generateFamilySecretKey()
        val rec = LocalFaceRecord(
            id = "f_norm_1",
            name = "سعيد",
            role = "عائلة",
            createdAt = "2026-12-11T01:00:00",
            updatedAt = 1_765_411_000_000L,
            deleted = false,
            imageFile = "",
            embedding = sampleEmbedding(0.25f)
        )
        val (ok, wire) = CloudFaceSyncEngine.encryptFacesVaultPure(listOf(rec), "عائلة-١٢٣٤٥٦", key)
        assertTrue(ok)
        val dec = CloudFaceSyncEngine.decryptFacesVaultPure(wire, "عائلة-123456", key)
        assertTrue(dec.ok)
        assertEquals("سعيد", dec.payloads.single().record.name)
    }

    @Test
    fun passphraseOnlyFallbackMode_roundTripsWithoutFamilyKey() {
        val rec = LocalFaceRecord(
            id = "f_pass_only",
            name = "عبد الله",
            role = "عائلة",
            createdAt = "2026-12-11T02:00:00",
            updatedAt = 1_765_412_000_000L,
            deleted = false,
            imageFile = "",
            embedding = sampleEmbedding(0.35f)
        )
        val (ok, wire) = CloudFaceSyncEngine.encryptFacesVaultPure(
            records = listOf(rec),
            passphrase = "LocalOnlyPass#77",
            familyKey32 = null
        )
        assertTrue(ok)

        val decOk = CloudFaceSyncEngine.decryptFacesVaultPure(wire, "LocalOnlyPass#77", null)
        assertTrue(decOk.ok)
        assertEquals("عبد الله", decOk.payloads.single().record.name)

        val decBad = CloudFaceSyncEngine.decryptFacesVaultPure(wire, "DifferentPass#77", null)
        assertFalse(decBad.ok)
    }

    @Test
    fun cloudMergeWithThumbnailsAndTombstones_addsPortraitAndPropagatesDelete() {
        val existingFaceToDelete = LocalFaceRecord(
            id = "f_delete_me",
            name = "زائر قديم",
            role = "ضيف",
            createdAt = "2026-12-01T10:00:00",
            updatedAt = 1_000L,
            deleted = false,
            imageFile = "f_delete_me.jpg",
            embedding = sampleEmbedding(0.05f)
        )
        val incomingDeleteTombstone = IncomingFacePayload(
            record = existingFaceToDelete.copy(deleted = true, updatedAt = 5_000L),
            imageB64 = null
        )
        val newThumbB64 = Base64.getEncoder().encodeToString(ByteArray(16_384) { 0x5A })
        val incomingNewPerson = IncomingFacePayload(
            record = LocalFaceRecord(
                id = "f_new_family",
                name = "مريم",
                role = "عائلة",
                createdAt = "2026-12-11T03:00:00",
                updatedAt = 6_000L,
                deleted = false,
                imageFile = "f_new_family.jpg",
                embedding = sampleEmbedding(0.45f)
            ),
            imageB64 = newThumbB64
        )

        val merged = FaceTransferEngine.mergeFaces(
            existing = listOf(existingFaceToDelete),
            incoming = listOf(incomingDeleteTombstone, incomingNewPerson),
            isExplicitPinImport = false
        )
        assertEquals(1, merged.addedCount)
        assertEquals(newThumbB64, merged.imagesToWrite["f_new_family.jpg"])
        assertTrue(merged.filesToDelete.contains("f_delete_me.jpg"))
        val recDeleted = merged.mergedRecords.first { it.id == "f_delete_me" }
        assertTrue(recDeleted.deleted)
        val recNew = merged.mergedRecords.first { it.id == "f_new_family" }
        assertFalse(recNew.deleted)
        assertEquals("مريم", recNew.name)
    }

    @Test
    fun fcmWakeSyncFaces_zeroPiiUnder200Bytes() {
        val key = FcmPrivacyEngine.generateFamilySecretKey()
        val ts = 1_765_420_000_000L
        val payload = FcmWakePayload(
            version = 1,
            eventKind = FcmWakeEventKind.SYNC_FACES,
            timestampMs = ts,
            eventId = "faces_1765420000000",
            source = "relay"
        )
        val canonical = FcmPrivacyEngine.serializeCanonicalWakeJson(payload)
        assertTrue(canonical.contains("\"ev\":\"sync_faces\""))
        val wire = FcmPrivacyEngine.encryptWakePayload(payload, key)
        assertTrue("Expected < 200 B wake envelope, got ${wire.length}", wire.length < 200)
        assertFalse(wire.contains("sync_faces"))
        val res = FcmPrivacyEngine.decryptAndValidateWake(wire, key, nowMs = ts + 1_000L)
        assertEquals(FcmWakeValidationResult.Accepted(payload), res)
    }
}

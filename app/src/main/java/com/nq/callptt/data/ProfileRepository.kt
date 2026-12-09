package com.nq.callptt.data

import kotlinx.coroutines.flow.Flow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

class ProfileRepository(private val dao: ProfileDao) {

    val profile: Flow<ProfileEntity?> = dao.observe()

    suspend fun get(): ProfileEntity? = dao.get()

    suspend fun save(name: String, code: String, department: String, deviceName: String): ProfileEntity {
        val existing = dao.get()
        val p = ProfileEntity(
            deviceId = existing?.deviceId ?: UUID.randomUUID().toString(),
            name = name.trim(),
            code = code.trim(),
            department = department.trim(),
            deviceName = deviceName.trim(),
            adminPinHash = existing?.adminPinHash,
            adminPinSalt = existing?.adminPinSalt,
            createdAt = existing?.createdAt ?: System.currentTimeMillis()
        )
        dao.upsert(p)
        return p
    }

    suspend fun setAdminPin(pin: String) {
        val p = dao.get() ?: return
        val saltBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val salt = saltBytes.joinToString("") { "%02x".format(it) }
        dao.upsert(p.copy(adminPinHash = hash(salt, pin), adminPinSalt = salt))
    }

    /** True when no PIN is configured yet, or when the PIN matches. */
    suspend fun verifyAdminPin(pin: String): Boolean {
        val p = dao.get() ?: return false
        val h = p.adminPinHash ?: return true
        val salt = p.adminPinSalt ?: return false
        return MessageDigest.isEqual(h.toByteArray(), hash(salt, pin).toByteArray())
    }

    private fun hash(salt: String, pin: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest((salt + ":" + pin).toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

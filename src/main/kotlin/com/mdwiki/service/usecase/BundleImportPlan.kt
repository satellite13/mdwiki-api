package com.mdwiki.service.usecase

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.dto.BundleSlugRemap
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

/**
 * План импорта bundle — результат prepare-фазы [ImportBundleUseCase]: созданные папки, распределённые
 * slug'и и загруженные вложения. Определяет всё, что нужно для постраничного импорта, поэтому
 * durable-job ([com.mdwiki.service.jobs.BundleImportJobHandler]) чекпоинтит его в `jobs.params`
 * ([toJson]/[fromParams]) и на resume продолжает по нему: распределение slug'ов и имена папок зависят
 * от состояния БД на момент prepare, повторный подсчёт в следующей попытке дал бы другие значения
 * (и ссылки в оставшихся страницах указывали бы не туда).
 *
 * Только конструкторные свойства (никаких вычисляемых `val`-геттеров): Jackson сериализует план целиком
 * через `valueToTree` и читает `treeToValue` по конструктору — лишний геттер стал бы неизвестным полем.
 */
data class BundleImportPlan(
    /** slug в bundle → выделенный slug в вики (совпадает, если коллизии не было); при дубле slug — последний. */
    val slugMap: Map<String, String>,
    /** Созданные папки subtree: путь сегментами (от targetFolderId) → id. */
    val folders: List<PlannedFolder>,
    /** Вложения: storedName в bundle → storedName загруженного файла (файлы, которых в zip не было, пропущены). */
    val attachments: Map<String, String>,
    /**
     * sha-256 zip'а на prepare — ставит [com.mdwiki.service.jobs.BundleImportJobHandler] (use case
     * получает уже распакованный каталог). На resume сверяется с текущим файлом: тот же набор slug'ов,
     * но другое содержимое (zip подменили между попытками) → FAILED. `null` в stored-плане — план без
     * отпечатка, сверить нельзя → тоже отказ.
     */
    val zipSha256: String? = null
) {
    data class PlannedFolder(val path: List<String>, val id: UUID)

    /** Как [com.mdwiki.dto.BundleImportResponse.remappedSlugs]: только разрешённые коллизии. */
    fun remappedSlugs(): List<BundleSlugRemap> =
        slugMap.filter { (from, to) -> from != to }.map { (from, to) -> BundleSlugRemap(from, to) }

    fun folderIdForPath(folderPath: List<String>): UUID? = folders.firstOrNull { it.path == folderPath }?.id

    /** План — сам объект JSON: `jobs.params.plan`. */
    fun toJson(mapper: ObjectMapper): JsonNode = mapper.valueToTree(this)

    companion object {
        /** Ключ плана в `jobs.params` — резервированное поле поверх пользовательских `zipPath`/`targetFolderId`. */
        const val PLAN_KEY = "plan"

        /** Отпечаток zip'а для [zipSha256]: hex sha-256 файла (объём ≤ `mdwiki.bundle.max-size`). */
        fun sha256Of(zip: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(zip).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** План из `jobs.params`; `null` — поля нет (fresh start, план ещё не записан). */
        fun fromParams(mapper: ObjectMapper, params: JsonNode): BundleImportPlan? {
            val node = params.get(PLAN_KEY) ?: return null
            return try {
                mapper.treeToValue(node, BundleImportPlan::class.java)
            } catch (e: Exception) {
                // содержимое params в ошибку не интерполируем (jobs.error виден owner'у)
                throw IllegalArgumentException("Stored job params carry a malformed import plan")
            }
        }
    }
}

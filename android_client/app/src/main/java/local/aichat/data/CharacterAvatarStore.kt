package local.aichat.data

import org.json.JSONObject

private const val AvatarContents = "character_avatars"
internal const val CharacterAvatarEntity = "character_avatar"

/** 角色与预设共用账号本地的头像正文，资料实体只保存引用。 */
internal class CharacterAvatarStore(private val local: LocalStore) {
    /** 同步页在同一个事务里先保存头像，再保存引用和游标。 */
    fun applyPage(session: Session, avatars: Map<String, String>) {
        for ((id, image) in avatars) save(session, id, image)
    }

    /** 同步暂缓时，直接回执仍同时保存头像和引用。 */
    fun applyReceipt(session: Session, value: JSONObject, apply: (JSONObject) -> Unit) {
        val avatars = value.optJSONObject(AvatarContents)
        if (avatars == null) {
            apply(value)
            return
        }
        val projection = JSONObject()
        for (key in value.keys()) {
            if (key != AvatarContents) projection.put(key, value.get(key))
        }
        val database = local.writableDatabase
        database.beginTransaction()
        try {
            for (id in avatars.keys()) save(session, id, avatars.getString(id))
            apply(projection)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** 编辑和复制仍使用完整的可见配置，头像从本机缓存取出。 */
    fun configuration(session: Session, projection: JSONObject): JSONObject {
        val avatar = if (projection.isNull("avatar_id")) null else {
            local.entity(session, CharacterAvatarEntity, projection.getString("avatar_id"))?.getString("data")
        }
        return projection.getJSONObject("config").put("avatar", avatar ?: JSONObject.NULL)
    }

    private fun save(session: Session, id: String, image: String) {
        if (local.entity(session, CharacterAvatarEntity, id) == null) {
            local.saveEntity(session, CharacterAvatarEntity, id, JSONObject().put("data", image))
        }
    }
}

package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.domain.PersonFields
import java.util.UUID

/** A draft UUID belongs to this confirmation only. Retrying it must never adopt a namesake. */
internal sealed class DetailSampleTarget(val person: Person) {
    class Existing(person: Person) : DetailSampleTarget(person)
    class Draft(name: String) : DetailSampleTarget(
        Person(UUID.randomUUID().toString(), name.trim().also { PersonFields(it).validate() })
    )

    fun requireCurrent(current: Person?) {
        require(if (this is Draft) current == null else current == person && !person.deleted && person.mergedInto == null) {
            "人物资料或授权已变化，请重新选择"
        }
    }

    fun requireUnique(people: List<Person>) {
        if (this is Draft) require(people.none { !it.deleted && it.mergedInto == null && it.name == person.name }) {
            DUPLICATE_NAME
        }
    }

    companion object {
        const val DUPLICATE_NAME = "已有同名人物，请选择已有档案"
    }
}

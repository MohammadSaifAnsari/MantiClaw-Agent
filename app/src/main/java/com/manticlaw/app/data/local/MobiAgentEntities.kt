package com.manticlaw.app.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Tier 1: User Profile Memory (persistent personal facts extracted from sessions).
 */
@Entity(
    tableName = "user_profile_memories",
    indices = [
        Index("keywords"),
        Index("createdAt"),
        Index("sourceSessionId"),
    ],
)
data class UserProfileMemoryEntity(
    @PrimaryKey val id: String,
    val text: String,
    val keywords: String,
    val embedding: ByteArray,
    val sourceSessionId: String,
    val createdAt: Long,
    val confidence: Float = 1.0f,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as UserProfileMemoryEntity
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

/**
 * Tier 2: Experience Templates (auto-generated from successful trajectories).
 */
@Entity(
    tableName = "experience_templates",
    indices = [
        Index("appPackage"),
        Index("createdAt"),
        Index("lastUsed"),
    ],
)
data class ExperienceTemplateEntity(
    @PrimaryKey val id: String,
    val appPackage: String,
    val taskPattern: String,
    val procedure: String,
    val embedding: ByteArray,
    val successCount: Int = 1,
    val isRecoveryPath: Boolean = false,
    val sourceSessionId: String,
    val createdAt: Long,
    val lastUsed: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as ExperienceTemplateEntity
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

/**
 * Tier 3: ActTree Nodes (UI states in the replay DAG).
 */
@Entity(
    tableName = "act_tree_nodes",
    indices = [
        Index("appPackage"),
        Index("createdAt"),
    ],
)
data class ActTreeNodeEntity(
    @PrimaryKey val id: String,
    val appPackage: String,
    val stateEmbedding: ByteArray,
    val stateDescription: String,
    val createdAt: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as ActTreeNodeEntity
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

/**
 * Tier 3: ActTree Edges (action transitions between UI states).
 */
@Entity(
    tableName = "act_tree_edges",
    indices = [
        Index("fromNodeId"),
        Index("toNodeId"),
    ],
    foreignKeys = [
        ForeignKey(
            entity = ActTreeNodeEntity::class,
            parentColumns = ["id"],
            childColumns = ["fromNodeId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ActTreeNodeEntity::class,
            parentColumns = ["id"],
            childColumns = ["toNodeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ActTreeEdgeEntity(
    @PrimaryKey val id: String,
    val fromNodeId: String,
    val toNodeId: String,
    val serializedAction: String,
    val taskDescriptionsJson: String,
    val taskEmbeddingsBlob: ByteArray,
    val replaySuccessCount: Int = 0,
    val replayFailureCount: Int = 0,
    val createdAt: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as ActTreeEdgeEntity
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

/**
 * Proactive trigger entity for autonomous background execution.
 */
@Entity(
    tableName = "proactive_triggers",
    indices = [
        Index("enabled"),
        Index("condition"),
        Index("createdAt"),
    ],
)
data class ProactiveTriggerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val condition: String, // TIME_SCHEDULE, APP_OPENED, NOTIFICATION_KEYWORD, BATTERY_LOW, SCREEN_ON
    val conditionParamsJson: String,
    val goalTemplate: String,
    val enabled: Boolean = true,
    val requiresConfirmation: Boolean = true,
    val autoExecute: Boolean = false,
    val createdAt: Long,
    val lastFiredAt: Long? = null,
)

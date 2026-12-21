package org.ninelym.layla.tasker

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * A stored workflow. Steps are JSON (see [WorkflowCodec]).
 */
@Entity(tableName = "workflows")
data class WorkflowEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val stepsJson: String,
    val triggerType: String?,
    val triggerSchedule: String?,
    val triggerEvent: String?,
    val createdAt: Long,
    val enabled: Boolean
)

/**
 * A stored workflow run (its context variables are not kept).
 */
@Entity(tableName = "workflow_executions", indices = [Index("workflowId")])
data class WorkflowExecutionEntity(
    @PrimaryKey val id: String,
    val workflowId: String,
    val startTime: Long,
    val endTime: Long?,
    val status: String,
    val error: String?,
    val result: String?
)

/**
 * Workflow and run history queries.
 */
@Dao
interface WorkflowDao {
    /** Insert or replace a workflow. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWorkflow(workflow: WorkflowEntity)

    /** All workflows, oldest first. */
    @Query("SELECT * FROM workflows ORDER BY createdAt ASC")
    suspend fun getWorkflows(): List<WorkflowEntity>

    /** One workflow. */
    @Query("SELECT * FROM workflows WHERE id = :id")
    suspend fun getWorkflow(id: String): WorkflowEntity?

    /** Delete a workflow. */
    @Query("DELETE FROM workflows WHERE id = :id")
    suspend fun deleteWorkflow(id: String): Int

    /** Record a run. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertExecution(execution: WorkflowExecutionEntity)

    /** Most recent runs, newest first. */
    @Query("SELECT * FROM workflow_executions ORDER BY startTime DESC LIMIT :limit")
    suspend fun recentExecutions(limit: Int): List<WorkflowExecutionEntity>

    /** Delete the runs of a workflow. */
    @Query("DELETE FROM workflow_executions WHERE workflowId = :workflowId")
    suspend fun deleteExecutions(workflowId: String)
}

/**
 * Room database owned by the AI-workflow feature.
 */
@Database(entities = [WorkflowEntity::class, WorkflowExecutionEntity::class], version = 1, exportSchema = false)
abstract class WorkflowDatabase : RoomDatabase() {
    /** Workflow DAO. */
    abstract fun workflowDao(): WorkflowDao

    /** Process-wide instance. */
    companion object {
        @Volatile private var instance: WorkflowDatabase? = null

        /** The app's workflow database (one instance per process). */
        fun get(context: Context): WorkflowDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, WorkflowDatabase::class.java, "layla_workflows.db")
                .build().also { instance = it }
        }
    }
}

/**
 * Where [AdvancedTaskerWorkflowService] keeps workflows and run history.
 */
interface WorkflowStore {
    /** All stored workflows. */
    suspend fun loadWorkflows(): List<Workflow>
    /** Insert or replace [workflow]; it must be [WorkflowCodec.isPersistable]. */
    suspend fun saveWorkflow(workflow: Workflow)
    /** Delete a workflow and its history. */
    suspend fun deleteWorkflow(workflowId: String)
    /** Record a finished run. */
    suspend fun saveExecution(execution: WorkflowExecution)
    /** The most recent [limit] runs, newest first. */
    suspend fun loadExecutions(limit: Int): List<WorkflowExecution>
}

/**
 * [WorkflowStore] on a [WorkflowDatabase].
 */
class RoomWorkflowStore(private val dao: WorkflowDao) : WorkflowStore {

    override suspend fun loadWorkflows(): List<Workflow> = dao.getWorkflows().map { e ->
        Workflow(
            id = e.id,
            name = e.name,
            description = e.description,
            steps = WorkflowCodec.decodeSteps(e.stepsJson),
            trigger = e.triggerType?.let { WorkflowTrigger(TriggerType.valueOf(it), e.triggerSchedule, e.triggerEvent) },
            createdAt = e.createdAt,
            enabled = e.enabled,
            persisted = true
        )
    }

    override suspend fun saveWorkflow(workflow: Workflow) {
        dao.upsertWorkflow(
            WorkflowEntity(
                id = workflow.id,
                name = workflow.name,
                description = workflow.description,
                stepsJson = WorkflowCodec.encodeSteps(workflow.steps),
                triggerType = workflow.trigger?.type?.name,
                triggerSchedule = workflow.trigger?.schedule,
                triggerEvent = workflow.trigger?.event,
                createdAt = workflow.createdAt,
                enabled = workflow.enabled
            )
        )
    }

    override suspend fun deleteWorkflow(workflowId: String) {
        dao.deleteWorkflow(workflowId)
        dao.deleteExecutions(workflowId)
    }

    override suspend fun saveExecution(execution: WorkflowExecution) {
        dao.insertExecution(
            WorkflowExecutionEntity(
                id = execution.id,
                workflowId = execution.workflowId,
                startTime = execution.startTime,
                endTime = execution.endTime,
                status = execution.status.name,
                error = execution.error,
                result = execution.result?.toString()?.take(4000)
            )
        )
    }

    override suspend fun loadExecutions(limit: Int): List<WorkflowExecution> = dao.recentExecutions(limit).map { e ->
        WorkflowExecution(
            id = e.id,
            workflowId = e.workflowId,
            startTime = e.startTime,
            endTime = e.endTime,
            status = WorkflowStatus.valueOf(e.status),
            context = mutableMapOf(),
            result = e.result,
            error = e.error
        )
    }
}

package org.stuvvion.cx.tenancy.adapter

import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.tenancy.application.TenantRepository
import org.stuvvion.cx.tenancy.application.TenantService
import org.stuvvion.cx.tenancy.domain.Tenant

@Repository
class R2dbcTenantRepository(private val db: DatabaseClient) : TenantRepository {
    override suspend fun find(id: UUID): Tenant? = db.sql("SELECT * FROM tenant WHERE id = :id").bind("id", id)
        .map { r -> Tenant(r.uuid("id"), r.text("name"), r.instant("created_at")) }.awaitSingleOrNull()

    override suspend fun insert(tenant: Tenant) = db.sql("INSERT INTO tenant (id, name, created_at) VALUES (:id, :name, :created)")
        .bind("id", tenant.id).bind("name", tenant.name).bind("created", tenant.createdAt.utc()).await()

    override suspend fun rename(id: UUID, name: String) = db.sql("UPDATE tenant SET name = :name WHERE id = :id").bind("id", id).bind("name", name).await()
}

data class RenameTenantRequest(val name: String)

@RestController
@RequestMapping("/api/v1")
class WorkspaceController(private val tenants: TenantService) {
    @GetMapping("/me")
    suspend fun me(caller: Caller) = tenants.workspace(caller)

    @PostMapping("/tenant") @ResponseStatus(HttpStatus.CREATED)
    suspend fun provision(caller: Caller) = tenants.provision(caller)

    @PutMapping("/tenant")
    suspend fun rename(caller: Caller, @RequestBody body: RenameTenantRequest) = tenants.rename(caller, body.name)
}

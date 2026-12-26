package org.stuvvion.cx.identity.adapter

import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.identity.application.MemberFilter
import org.stuvvion.cx.identity.application.MemberService
import org.stuvvion.cx.identity.application.RoleService
import org.stuvvion.cx.identity.application.Submitted
import org.stuvvion.cx.identity.domain.Member
import org.stuvvion.cx.identity.domain.MemberStatus
import org.stuvvion.cx.identity.domain.Role
import org.stuvvion.cx.shared.domain.Caller

data class RoleReference(val id: UUID, val name: String)
data class MemberResponse(
    val id: UUID, val email: String, val displayName: String, val status: MemberStatus, val roles: List<RoleReference>,
    val createdAt: Instant, val activatedAt: Instant?, val version: Long, val permissions: List<String>,
)
data class InviteMemberRequest(val email: String, val displayName: String, val roleIds: Set<UUID>)
data class ChangeRolesRequest(val roleIds: Set<UUID>, val version: Long)
data class VersionRequest(val version: Long)
data class RenameMemberRequest(val displayName: String, val version: Long)
data class RoleResponse(val id: UUID, val name: String, val description: String, val system: Boolean, val permissions: List<String>, val version: Long)
data class CreateRoleRequest(val name: String, val description: String = "", val permissions: Set<String>)
data class UpdateRoleRequest(val name: String, val description: String = "", val permissions: Set<String>, val version: Long)
data class PermissionResponse(val code: String, val description: String)

private fun Member.toResponse() = MemberResponse(id, email, displayName, status, roles.map { RoleReference(it.id, it.name) }, createdAt, activatedAt, version, permissions.map { it.code }.sorted())
private fun Role.toResponse() = RoleResponse(id, name, description, system, permissions.map { it.code }.sorted(), version)

private fun <T, R : Any> Submitted<T>.reply(body: (T) -> R): ResponseEntity<R> = ResponseEntity.status(if (pending) HttpStatus.ACCEPTED else HttpStatus.OK).body(body(value))

@RestController
@RequestMapping("/api/v1/members")
class MemberController(private val members: MemberService) {
    /** Ordenadas por correo. Para seguir, repite con `after` = último correo recibido. */
    @GetMapping
    suspend fun page(
        caller: Caller, @RequestParam search: String?, @RequestParam status: MemberStatus?, @RequestParam roleId: UUID?,
        @RequestParam after: String?, @RequestParam(defaultValue = "50") limit: Int,
    ) = members.page(caller, MemberFilter(search, status, roleId), after, limit).map { it.toResponse() }

    @PutMapping("/{id}")
    suspend fun rename(caller: Caller, @PathVariable id: UUID, @RequestBody body: RenameMemberRequest) = members.rename(caller, id, body.displayName, body.version).toResponse()

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun invite(caller: Caller, @RequestBody body: InviteMemberRequest) = members.invite(caller, body.email, body.displayName, body.roleIds).toResponse()

    /** Cuerpo: correo;nombre;roles, una persona por línea. */
    @PostMapping("/bulk", consumes = ["text/csv", "text/plain"])
    suspend fun inviteMany(caller: Caller, @RequestBody text: String, @RequestParam(defaultValue = "false") dryRun: Boolean) = members.inviteMany(caller, text, dryRun)

    /** 202 si espera a que otra persona lo apruebe. */
    @PutMapping("/{id}/roles")
    suspend fun changeRoles(caller: Caller, @PathVariable id: UUID, @RequestBody body: ChangeRolesRequest) = members.changeRoles(caller, id, body.roleIds, body.version).reply { it.toResponse() }

    @PostMapping("/{id}/suspension")
    suspend fun suspendAccess(caller: Caller, @PathVariable id: UUID, @RequestBody body: VersionRequest) = members.suspendAccess(caller, id, body.version).toResponse()

    @PostMapping("/{id}/reactivation")
    suspend fun reactivate(caller: Caller, @PathVariable id: UUID, @RequestBody body: VersionRequest) = members.reactivate(caller, id, body.version).toResponse()

    @PostMapping("/{id}/invitation")
    suspend fun resendInvitation(caller: Caller, @PathVariable id: UUID) = members.resendInvitation(caller, id).toResponse()

    @PostMapping("/{id}/second-step-reset") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun resetSecondStep(caller: Caller, @PathVariable id: UUID) = members.resetSecondStep(caller, id)

    @PostMapping("/{id}/company-unlink") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun unlinkCompany(caller: Caller, @PathVariable id: UUID) = members.unlinkCompany(caller, id)

    /** Quien fue invitado entra por primera vez. */
    @PostMapping("/activation")
    suspend fun activate(caller: Caller) = members.activate(caller).toResponse()
}

@RestController
@RequestMapping("/api/v1")
class RoleController(private val roles: RoleService) {
    @GetMapping("/permissions")
    fun permissions() = Permission.entries.map { PermissionResponse(it.code, it.description) }

    @GetMapping("/roles")
    suspend fun all(caller: Caller) = roles.all(caller).map { it.toResponse() }

    @PostMapping("/roles") @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody body: CreateRoleRequest) = roles.create(caller, body.name, body.description, body.permissions).toResponse()

    @PutMapping("/roles/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody body: UpdateRoleRequest) = roles.update(caller, id, body.name, body.description, body.permissions, body.version).reply { it.toResponse() }

    @DeleteMapping("/roles/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(caller: Caller, @PathVariable id: UUID) = roles.delete(caller, id)
}

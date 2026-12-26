package org.stuvvion.cx.identity.adapter

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.UUID
import org.stuvvion.cx.identity.application.CompanyTokens
import org.stuvvion.cx.identity.domain.SsoSession
import org.stuvvion.cx.shared.adapter.COMPANY_ISSUER
import org.stuvvion.cx.shared.adapter.companyTokenKey
import org.stuvvion.cx.shared.application.SecretBox

/** Los emite y los comprueba este mismo servidor: basta una clave simétrica. Llevan las mismas afirmaciones que los de Management. */
class HmacCompanyTokens(private val box: SecretBox, private val clock: Clock) : CompanyTokens {
    override fun issue(tenantId: UUID, subject: UUID, session: SsoSession, expiresAt: Instant): String {
        val claims = JWTClaimsSet.Builder().issuer(COMPANY_ISSUER).subject(subject.toString()).issueTime(Date.from(clock.instant())).expirationTime(Date.from(expiresAt))
            .claim("org_id", tenantId.toString()).claim("role", "MEMBER").claim("sid", session.id.toString()).build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(companyTokenKey(box))) }.serialize()
    }
}

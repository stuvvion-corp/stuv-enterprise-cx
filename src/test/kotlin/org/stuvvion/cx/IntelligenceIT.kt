package org.stuvvion.cx

import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.stuvvion.cx.intelligence.application.Analyst
import org.stuvvion.cx.support.HttpIT
import org.stuvvion.cx.support.Person
import org.stuvvion.cx.support.TestDatabase
import org.stuvvion.cx.support.eventually
import tools.jackson.databind.JsonNode

/** Fase 11: de los datos de cada módulo a los tableros, los pronósticos, los hallazgos y la decisión de una persona. */
@Tag("integration")
class IntelligenceIT : HttpIT() {
    @Autowired lateinit var analyst: Analyst
    private val base = "/api/v1/intelligence"
    private val today = LocalDate.now(ZoneId.of("America/Guayaquil"))
    private fun JsonNode.version() = this["version"].longValue()
    private fun JsonNode.indicator(code: String) = this["indicators"].toList().first { it.text("code") == code }

    private inner class Space {
        val admin = workspace()
        private val adminId = admin.get("/api/v1/members").ok().toList().first().text("id")
        val bankA = institution("AAA")
        val bankB = institution("BBB")
        fun institution(code: String) = admin.post("/api/v1/institutions", mapOf("code" to code, "name" to "Banco $code", "kind" to "BANK")).ok(201).text("id")

        fun sql(vararg statements: String) = TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().use { s ->
                s.execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
                for (text in statements) s.execute(text.replace(Regex("(?<!:):t\\b"), "'${admin.organization}'").replace(Regex("(?<!:):me\\b"), "'$adminId'"))
            }
        }
        fun count(query: String): Long = TestDatabase.connect(TestDatabase.APP).use { c ->
            c.createStatement().use { s ->
                s.execute("SELECT set_config('app.tenant_id', '${admin.organization}', false)")
                s.executeQuery(query).use { it.next(); it.getLong(1) }
            }
        }
        fun analyse() = runBlocking { analyst.work(admin.organization) }
        /** La siguiente revisión completa, como si fuera otro día. */
        fun nextDay() { sql("UPDATE metric_refresh SET reviewed_on = reviewed_on - 1"); analyse() }

        val queue = UUID.randomUUID()
        val campaign = UUID.randomUUID()
        /** 70 días de llamadas de [bankA]: 40 al día, 5 abandonadas; ayer solo 2. De 18:00 a 19:00 se contacta mucho mejor. */
        fun calls() {
            val done = UUID.randomUUID()
            sql(
                "INSERT INTO contact_queue (id, tenant_id, name, sla_seconds, sla_target, skills, active) VALUES ('$queue', :t, 'Ventas', 20, 80, '{}', true)",
                """INSERT INTO contact_campaign (id, tenant_id, institution_id, code, status, name, direction, purpose, queue_id, strategy, priority, max_attempts, retry_minutes, days, opens_at, closes_at)
                   VALUES ('$campaign', :t, '$bankA', 'TARJETAS', 'ACTIVE', 'Tarjetas', 'OUTBOUND', 'SALES', '$queue', 'PREVIEW', 5, 5, 60, '{1,2,3,4,5}', '08:00', '20:00')""",
                "INSERT INTO disposition (id, tenant_id, name, result, active) VALUES ('$done', :t, 'Fin', 'OTHER', true)",
                """INSERT INTO interaction (id, tenant_id, institution_id, campaign_id, queue_id, direction, phone, status, agent_id, created_at, queued, started_at, ended_at, closed_at, disposition_id, disposition_version, result, end_reason)
                   SELECT gen_random_uuid(), :t, '$bankA', '$campaign', '$queue', CASE WHEN lost THEN 'INBOUND' ELSE 'OUTBOUND' END, '+593991234567', CASE WHEN lost THEN 'ABANDONED' ELSE 'CLOSED' END, CASE WHEN NOT lost THEN :me::uuid END, at, n % 2 = 0,
                       CASE WHEN NOT lost THEN at + interval '10 s' END, CASE WHEN NOT lost THEN at + interval '190 s' END, at + interval '210 s', CASE WHEN NOT lost THEN '$done'::uuid END, CASE WHEN NOT lost THEN 1 END,
                       CASE WHEN NOT lost THEN CASE WHEN n % 40 IN (1, 3, 5, 7, 11) OR n % 40 = 20 THEN 'SUCCESS' ELSE 'NOT_REACHED' END END, CASE WHEN lost THEN 'Colgó' END
                   FROM (SELECT d, n, n % 8 = 0 AS lost, ((date '$today' - d) + make_time(CASE WHEN n % 40 IN (1, 3, 5, 7, 9, 11) THEN 18 ELSE 10 END, n % 60, 0)) AT TIME ZONE 'America/Guayaquil' AS at
                         FROM generate_series(1, 70) d, generate_series(1, 40) n WHERE d > 1 OR n <= 2) x""",
            )
        }
    }

    @Test fun `each area adds up what happened, by day and by what it can be split into`() {
        val s = Space()
        s.calls()
        val customer = s.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Ana", "institutionId" to s.bankA)).ok(201)["customer"].text("id")
        fun sale(amount: String, bank: String? = s.bankA) = s.admin.post("/api/v1/sales", mapOf("customerId" to if (bank == null) s.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Propia")).ok(201)["customer"].text("id") else customer, "product" to "Tarjeta", "amount" to amount)).ok(201)["sale"]
        sale("100.00"); sale("50.50"); sale("10.00", null)
        sale("999.00").let { s.admin.post("/api/v1/sales/${it.text("id")}/cancellation", mapOf("reason" to "Error", "version" to it.version())).ok() }
        assertTrue(s.admin.get("$base/dashboards/SALES").ok()["refreshedAt"].isNull)
        s.analyse()

        val sales = s.admin.get("$base/dashboards/SALES").ok()
        assertEquals("160.50", sales.indicator("SALES_AMOUNT").text("value"))
        assertEquals("25.0", sales.indicator("CANCELLED_SALES").text("value"))
        assertEquals("160.50", sales["series"].toList().first { it.text("code") == "SALES_AMOUNT" }["points"].toList().last().text("value"))
        val products = sales["tables"].toList().first { it.text("dimension") == "PRODUCT" }
        assertEquals(listOf("160.50", "3", "53.50", "25.0"), products["rows"][0]["values"].toList().map { it.stringValue() })
        val institutions = sales["tables"].toList().first { it.text("dimension") == "INSTITUTION" }["rows"].toList()
        assertEquals(listOf("Banco AAA" to "150.50", "Propio" to "10.00"), institutions.map { it.text("label") to it["values"][0].stringValue() })
        assertEquals("10.00", s.admin.get("$base/dashboards/SALES?own=true").ok().indicator("SALES_AMOUNT").text("value"))
        assertEquals("0.00", s.admin.get("$base/dashboards/SALES?institutionId=${s.bankB}").ok().indicator("SALES_AMOUNT").text("value"))

        val from = today.minusDays(9)
        val contact = s.admin.get("$base/dashboards/CONTACT_CENTER?from=$from&to=${today.minusDays(2)}").ok()
        assertEquals("320", contact.indicator("CALLS").text("value"))
        assertEquals("25.0", contact.indicator("ABANDONMENT").text("value"))
        assertEquals("75.0", contact.indicator("SERVICE_LEVEL").text("value"))
        assertEquals("200.0", contact.indicator("HANDLE_TIME").text("value"))
        assertEquals("0.0", contact.indicator("CALLS").text("change"))
        assertEquals(setOf("Tarjetas", "Ventas"), contact["tables"].toList().take(2).map { it["rows"][0].text("label") }.toSet())
        // Repetirlo no suma dos veces.
        s.analyse(); s.nextDay()
        assertEquals("160.50", s.admin.get("$base/dashboards/SALES").ok().indicator("SALES_AMOUNT").text("value"))
        for (area in listOf("EXECUTIVE", "MARKETING", "OPERATIONS", "REVENUE", "DATA_QUALITY")) s.admin.get("$base/dashboards/$area").ok()
        val report = http.get().uri("$base/dashboards/SALES/report").header("Authorization", "Bearer ${org.stuvvion.cx.support.FakeManagement.token(s.admin)}").exchange().expectBody(String::class.java).returnResult().responseBody!!
        assertTrue("\"Monto vendido\";\"160.50\"" in report, report)
        assertEquals(400, s.admin.get("$base/dashboards/OTRO").status)
        assertEquals(400, s.admin.get("$base/dashboards/SALES?from=$today&to=${today.minusDays(1)}").status)
    }

    @Test fun `people see only their areas and their institutions, and other spaces nothing`() {
        val s = Space()
        s.calls()
        s.analyse()
        val growth = role(s.admin, "Analista", "intelligence.read", "growth.read")
        val (analyst, _) = join(s.admin, growth)
        assertEquals(listOf("MARKETING", "SALES"), analyst.get("$base/areas").ok().toList().map { it.text("code") })
        assertEquals(403, analyst.get("$base/dashboards/CONTACT_CENTER").status)
        assertEquals(403, analyst.get("$base/forecasts/CALLS").status)
        assertTrue(analyst.get("$base/dashboards/EXECUTIVE").ok()["indicators"].toList().none { it.text("code") == "CALLS" })
        assertTrue(analyst.get("$base/findings").ok().isEmpty)

        val supervisor = role(s.admin, "Supervisor", "intelligence.read", "contact.supervise")
        val (outsider, _) = join(s.admin, supervisor)
        // Las llamadas son de un banco en el que no está autorizada.
        assertEquals("0", outsider.get("$base/dashboards/CONTACT_CENTER?from=${today.minusDays(30)}").ok().indicator("CALLS").text("value"))
        assertEquals(404, outsider.get("$base/dashboards/CONTACT_CENTER?institutionId=${s.bankA}").status)
        assertTrue(outsider.get("$base/findings").ok().isEmpty)
        assertFalse(s.admin.get("$base/findings").ok().isEmpty)

        val other = workspace()
        val finding = s.admin.get("$base/findings").ok()[0]
        assertEquals(404, other.get("$base/findings/${finding.text("id")}").status)
        assertEquals("0", other.get("$base/dashboards/CONTACT_CENTER").ok().indicator("CALLS").text("value"))
        assertEquals(404, other.get("$base/staffing?queueId=${s.queue}").status)
        val (nobody, _) = join(s.admin, role(s.admin, "Ventas", "growth.read"))
        assertEquals(403, nobody.get("$base/areas").status)
    }

    @Test fun `forecast and staffing come from the calls`() {
        val s = Space()
        s.calls()
        s.analyse()
        val forecast = s.admin.get("$base/forecasts/CALLS?days=14").ok()
        assertEquals(14, forecast["forecast"]["points"].size())
        assertTrue(forecast["reason"].isNull)
        assertEquals(40.0, forecast["forecast"]["points"][3]["value"].doubleValue(), 12.0)
        assertTrue("56 días" in s.admin.get("$base/forecasts/LEADS").ok().text("reason"))
        assertEquals(400, s.admin.get("$base/forecasts/SERVICE_LEVEL").status)

        val staffing = s.admin.get("$base/staffing?queueId=${s.queue}&weeks=4&shrinkage=30").ok()
        assertEquals(200, staffing["handleSeconds"].intValue())
        val busy = staffing["slots"].toList().maxBy { it["calls"].doubleValue() }
        assertTrue(busy["agents"].intValue() > 0 && busy["rostered"].intValue() > busy["agents"].intValue(), busy.toString())
    }

    @Test fun `a finding is traced from its evidence to the decision and is not repeated`() {
        val s = Space()
        s.calls()
        s.analyse()
        fun open() = s.admin.get("$base/findings?status=OPEN").ok().toList()
        val drop = assertNotNull(open().find { it.text("kind") == "CONTACT_ANOMALY" && it.text("title").startsWith("Llamadas: 2 el") }, open().toString())
        assertTrue(drop["evidence"].size() >= 3 && drop.text("method").isNotBlank())
        val window = assertNotNull(open().find { it.text("kind") == "CALL_WINDOW" }, open().toString())
        assertTrue("18:00 a 19:00" in window.text("title"))

        // Aceptar abre una tarea; no cambia la campaña.
        val queue = s.admin.post("/api/v1/operations/queues", mapOf("name" to "Mejoras")).ok(201)
        assertEquals("Mejoras", s.admin.get("$base/findings/queues").ok()[0].text("name"))
        val before = s.count("SELECT version FROM contact_campaign")
        val accepted = s.admin.post("$base/findings/${window.text("id")}/acceptance", mapOf("note" to "Probemos", "followUp" to mapOf("queueId" to queue.text("id"), "priority" to "HIGH"), "version" to window.version())).ok()
        assertEquals("ACCEPTED", accepted.text("status"))
        assertTrue(window.text("title") in s.admin.get("/api/v1/tasks/${accepted.text("taskId")}").ok().toString())
        assertEquals(before, s.count("SELECT version FROM contact_campaign"))
        assertEquals(409, s.admin.post("$base/findings/${window.text("id")}/dismissal", mapOf("reason" to "No", "version" to window.version())).status)
        assertEquals(400, s.admin.post("$base/findings/${drop.text("id")}/dismissal", mapOf("reason" to " ", "version" to drop.version())).status)
        s.admin.post("$base/findings/${drop.text("id")}/dismissal", mapOf("reason" to "Feriado", "version" to drop.version())).ok()
        assertTrue(actions(s.admin).containsAll(listOf("finding.accepted", "finding.dismissed")))

        // Lo decidido no vuelve a avisarse al día siguiente, aunque siga viéndose.
        s.nextDay()
        assertTrue(open().none { it.text("kind") == "CALL_WINDOW" || it.text("id") == drop.text("id") || it.text("title") == drop.text("title") })
        // La historia no se reescribe.
        val rewritten = runCatching { s.sql("UPDATE finding SET note = 'otra' WHERE id = '${window.text("id")}'") }
        assertTrue(rewritten.isFailure)
        val (reader, _) = join(s.admin, role(s.admin, "Lectura", "intelligence.read", "contact.supervise", "institutions.all"))
        assertEquals(403, reader.post("$base/findings/${drop.text("id")}/dismissal", mapOf("reason" to "No", "version" to 1)).status)
    }

    @Test fun `what stops happening closes itself and a flow can react to a finding`() {
        val s = Space()
        val queue = s.admin.post("/api/v1/operations/queues", mapOf("name" to "Entregas")).ok(201).text("id")
        s.sql("INSERT INTO work_item (id, tenant_id, queue_id, title, priority, status, created_at, created_by) SELECT gen_random_uuid(), :t, '$queue', 'Tarea ' || n, 'NORMAL', 'OPEN', now() - interval '3 days', 'prueba' FROM generate_series(1, 20) n")
        s.analyse()
        val backlog = s.admin.get("$base/findings?area=OPERATIONS").ok().toList().first { it.text("kind") == "BACKLOG" }
        assertTrue("Entregas" in backlog.text("title"))
        assertEquals(1, s.count("SELECT count(*) FROM outbox_event WHERE type = 'FindingOpened' AND entity_id = '${backlog.text("id")}'"))
        s.nextDay()
        assertEquals(1, s.count("SELECT count(*) FROM finding WHERE kind = 'BACKLOG'"))
        s.sql("UPDATE work_item SET status = 'CANCELLED', result = 'x', closed_at = now()")
        s.nextDay()
        assertEquals("EXPIRED", s.admin.get("$base/findings/${backlog.text("id")}").ok().text("status"))
    }

    @Test fun `each institution has its own lead model and open leads are ranked with reasons`() {
        val s = Space()
        fun leads(count: Int, status: String, bank: String, source: String, reason: String?) = """INSERT INTO lead (id, tenant_id, institution_id, name, phone, source, consent_channels, status, discard_reason, score, score_factors, customer_id, created_at)
            SELECT gen_random_uuid(), :t, '$bank', '$source $status ' || n, '+59399' || lpad(n::text, 7, '0'), '$source', '{}', '$status', ${reason?.let { "'$it'" } ?: "NULL"}, 10, '{}',
            ${if (status == "CONVERTED") "(SELECT id FROM customer WHERE institution_id = '$bank' LIMIT 1)" else "NULL"}, now() - make_interval(hours => n * 1000 / $count) FROM generate_series(1, $count) n"""
        for (bank in listOf(s.bankA, s.bankB)) s.admin.post("/api/v1/customers", mapOf("kind" to "PERSON", "name" to "Cliente", "institutionId" to bank)).ok(201)
        s.sql(
            leads(150, "CONVERTED", s.bankA, "REFERRAL", null), leads(50, "DISCARDED", s.bankA, "REFERRAL", "No"), leads(30, "CONVERTED", s.bankA, "WEB", null), leads(270, "DISCARDED", s.bankA, "WEB", "No"),
            leads(3, "NEW", s.bankA, "REFERRAL", null), leads(3, "NEW", s.bankA, "WEB", null), leads(5, "NEW", s.bankB, "WEB", null),
        )
        s.analyse()
        val models = s.admin.get("$base/lead-models").ok().toList().associateBy { it.text("institutionId") }
        assertTrue(models.getValue(s.bankA)["ready"].booleanValue(), models.toString())
        assertFalse(models.getValue(s.bankB)["ready"].booleanValue())
        val ranked = s.admin.get("$base/leads").ok().toList()
        assertEquals(6, ranked.size)
        assertTrue(ranked.take(3).all { it.text("name").startsWith("REFERRAL") && it["probability"].doubleValue() > 0.5 && it["reasons"][0].stringValue().startsWith("A favor") }, ranked.toString())
        assertEquals(10, ranked[0]["score"].intValue())
        // Un lead que cambia se vuelve a calcular en la siguiente vuelta; uno que termina deja de estar.
        val lead = ranked[5].text("leadId")
        s.sql("UPDATE lead SET source = 'REFERRAL', version = version + 1 WHERE id = '$lead'", "UPDATE lead SET status = 'DISCARDED', discard_reason = 'x' WHERE id = '${ranked[0].text("leadId")}'")
        s.analyse()
        assertEquals(5, s.admin.get("$base/leads").ok().size())
        assertTrue(s.admin.get("$base/leads/$lead").ok()["probability"].doubleValue() > 0.5)
        assertEquals(404, workspace().get("$base/leads/$lead").status)
    }

    @Test fun `back office, reconciliation, revenue and data problems become findings`() {
        val s = Space()
        val sent = UUID.randomUUID()
        val done = UUID.randomUUID()
        val text = UUID.randomUUID()
        val template = UUID.randomUUID()
        val last = UUID.randomUUID()
        val old = List(3) { UUID.randomUUID() }
        s.sql(
            "INSERT INTO operation_status (id, tenant_id, name, plan, active) VALUES ('$sent', :t, 'Enviada', '{\"name\":\"Enviada\",\"closes\":false}', true), ('$done', :t, 'Activada', '{\"name\":\"Activada\",\"closes\":true}', true)",
            "INSERT INTO bank_status (id, tenant_id, institution_id, code, original, first_seen_at) VALUES ('$text', :t, '${s.bankA}', 'EN RUTA', 'En ruta', now() - interval '5 days')",
            // 30 operaciones pasaron 3 días en «Enviada» y se activaron; 25 siguen ahí desde hace 40, y 8 esperan una equivalencia.
            """INSERT INTO bank_operation (id, tenant_id, institution_id, reference, amount, status_id, status_on, waiting_id, activated_on, data, reported_on, created_at, updated_at)
               SELECT gen_random_uuid(), :t, '${s.bankA}', 'op-' || n, 100, CASE WHEN n <= 30 THEN '$done'::uuid ELSE '$sent'::uuid END, date '$today' - 40, CASE WHEN n > 47 THEN '$text'::uuid END, CASE WHEN n <= 30 THEN date '$today' - 40 END, '{}',
               date '$today' - 43, now(), now() FROM generate_series(1, 55) n""",
            "INSERT INTO operation_event (tenant_id, operation_id, status_id, applied, happened_on, text, at, actor, milestone) SELECT :t, id, '$sent', true, date '$today' - 43, 'x', now(), 'banco', 'NONE' FROM bank_operation",
            "INSERT INTO operation_event (tenant_id, operation_id, status_id, applied, happened_on, text, at, actor, milestone) SELECT :t, id, '$done', true, date '$today' - 40, 'x', now(), 'banco', 'ACTIVATED' FROM bank_operation WHERE status_id = '$done'",
            "INSERT INTO revenue_operation (tenant_id, operation_id, obstacle, rated_at) SELECT :t, id, 'NO_AMOUNT', now() FROM bank_operation WHERE status_id = '$done'",
            *(old.withIndex().map { (i, id) -> "INSERT INTO reconciliation (id, tenant_id, institution_id, first_day, last_day, calculated_at, created_by) VALUES ('$id', :t, '${s.bankA}', date '$today' - ${20 + i * 10}, date '$today' - ${11 + i * 10}, now(), 'x')" } +
                old.map { "INSERT INTO reconciliation_item (tenant_id, reconciliation_id, item_key, operation_id, result) SELECT :t, '$it', id, id, 'MATCHED' FROM bank_operation" }).toTypedArray(),
            "INSERT INTO reconciliation (id, tenant_id, institution_id, first_day, last_day, calculated_at, created_by) VALUES ('$last', :t, '${s.bankA}', date '$today' - 9, date '$today' - 1, now(), 'x')",
            """INSERT INTO reconciliation_item (tenant_id, reconciliation_id, item_key, operation_id, result, sale_amount, bank_amount) SELECT :t, '$last', id, id, CASE WHEN status_id = '$sent' THEN 'AMOUNT_DIFFERS' ELSE 'MATCHED' END, 100, 104.5 FROM bank_operation""",
            "INSERT INTO customer (id, tenant_id, institution_id, kind, name, created_at, created_by) SELECT gen_random_uuid(), :t, '${s.bankA}', 'PERSON', 'Cliente ' || n, now(), 'x' FROM generate_series(1, 60) n",
            "INSERT INTO import_template (id, tenant_id, institution_id, name, active) VALUES ('$template', :t, '${s.bankA}', 'Estados', true)",
            "INSERT INTO import_template_version (tenant_id, template_id, number, plan, status, created_by, created_email, created_at) VALUES (:t, '$template', 1, '{}', 'DRAFT', :me, 'x', now())",
            "INSERT INTO import_file (id, tenant_id, institution_id, name, size, sha256, received_at) VALUES ('$sent', :t, '${s.bankA}', 'a.csv', 1, 'x', now())",
            """INSERT INTO import_batch (id, tenant_id, institution_id, file_id, channel, sender, actor_id, actor_email, created_at, status, template_id, template_version, total, valid, rejected)
               VALUES ('$done', :t, '${s.bankA}', '$sent', 'WEB', 'x', :me, 'x', now(), 'REVIEW', '$template', 1, 120, 80, 40)""",
            """INSERT INTO import_row (tenant_id, batch_id, number, raw, data, status, issues) SELECT :t, '$done', n, '{}', '{}', 'REJECTED', '[{"field":"cedula","message":"x"},{"field":null,"message":"y"}]' FROM generate_series(1, 40) n""",
        )
        s.analyse()
        val found = s.admin.get("$base/findings?limit=100").ok().toList().associateBy { it.text("kind") }
        fun title(kind: String) = assertNotNull(found[kind], "$kind en ${found.keys}").text("title")
        assertEquals("25 operaciones llevan demasiado tiempo en «Enviada»", title("STUCK_STATUS"))
        assertTrue("8 operaciones" in title("UNMAPPED_STATUS") && "«En ruta»" in found.getValue("UNMAPPED_STATUS").text("detail"))
        assertTrue("30 operaciones activadas" in title("UNBILLED") && "sin monto" in title("UNBILLED"))
        assertTrue("$4,50 de más" in title("REPEATED_DIFFERENCE"))
        title("RECONCILIATION_RATE")
        assertTrue("60 clientes" in title("UNREACHABLE"))
        assertTrue("33 %" in title("REJECTED_ROWS") && "«cedula»" in found.getValue("REJECTED_ROWS").text("detail"))
        assertTrue(found.values.all { it.text("institutionId") == s.bankA })
        assertEquals("33.3", s.admin.get("$base/dashboards/DATA_QUALITY").ok().indicator("REJECTED").text("value"))
        assertEquals("30", s.admin.get("$base/dashboards/OPERATIONS?from=${today.minusDays(60)}").ok().indicator("ACTIVATED").text("value"))
    }

    @Test fun `two replicas at once neither fail nor duplicate`() {
        val s = Space()
        s.calls()
        runBlocking { List(4) { async(kotlinx.coroutines.Dispatchers.IO) { analyst.work(s.admin.organization) } }.awaitAll() }
        eventually("la revisión") { s.admin.get("$base/dashboards/CONTACT_CENTER").ok().takeIf { !it["refreshedAt"].isNull } }
        assertEquals(2762, s.count("SELECT sum(value) FROM metric_day WHERE metric = 'CALLS' AND dimension = 'TOTAL'"))
        assertEquals(0, s.count("SELECT count(*) - count(DISTINCT key) FROM finding"))
    }
}

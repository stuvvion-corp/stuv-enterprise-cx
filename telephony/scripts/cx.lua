-- FreeSWITCH pregunta aquí por usuarios (directory) y troncales (sofia.conf); la respuesta es de CX.
-- Los identificadores que llegan de fuera se filtran: solo letras, números, punto, guion y guion bajo.
local api = freeswitch.API()
local env = function(name) return api:executeString("global_getvar " .. name) end

local function ask(path)
  local key = os.getenv("CX_NODE_KEY")
  local reply = api:executeString("curl " .. os.getenv("CX_URL") .. "/internal/telephony/" .. path .. " connect-timeout 3 timeout 5 append_headers X-Cx-Node-Key:" .. key)
  if reply and reply:sub(1, 4) == "<cx>" then return (reply:gsub("%s+$", "")):sub(5, -6) end
  freeswitch.consoleLog("err", "CX no respondió a " .. path:match("^%a+") .. "\n")
  return nil
end

local function document(section, body)
  XML_STRING = '<document type="freeswitch/xml"><section name="' .. section .. '">' .. body .. "</section></document>"
end

local section = XML_REQUEST["section"]
if section == "directory" then
  local user = params:getHeader("user") or ""
  if user:match("^[%w%.%-_]+$") and #user <= 120 then
    local found = ask("lines/" .. user)
    if found then document("directory", '<domain name="cx"><user id="' .. user .. '">' .. found .. "</user></domain>") end
  end
elseif section == "configuration" and XML_REQUEST["key_value"] == "sofia.conf" then
  -- El temporizador marca el ritmo del audio: sin él, tonos, música y grabaciones irían a la velocidad de lo que llega.
  local common = '<param name="rtp-timer-name" value="soft"/><param name="rtp-ip" value="' .. env("bind_ip") .. '"/><param name="sip-ip" value="' .. env("bind_ip") .. '"/><param name="ext-rtp-ip" value="' .. env("public_ip")
    .. '"/><param name="ext-sip-ip" value="' .. env("public_ip") .. '"/><param name="dialplan" value="XML"/><param name="dtmf-type" value="rfc2833"/><param name="user-agent-string" value="STUV CX"/>'
    .. '<param name="rtp-timeout-sec" value="60"/><param name="rtp-hold-timeout-sec" value="1800"/><param name="manage-presence" value="false"/><param name="nonce-ttl" value="60"/>'
    .. '<param name="inbound-codec-prefs" value="PCMU,PCMA,G722,opus"/><param name="outbound-codec-prefs" value="PCMU,PCMA"/><param name="inbound-codec-negotiation" value="generous"/>'
  -- Con puerto TLS, el nodo presenta su certificado (agent.pem) y comprueba el de cada carrier contra cafile.pem.
  local tls_port = env("tls_port")
  local tls = ""
  if tls_port and tls_port:match("^%d+$") then
    tls = '<param name="tls" value="true"/><param name="tls-only" value="false"/><param name="tls-bind-params" value="transport=tls"/><param name="tls-sip-port" value="' .. tls_port
      .. '"/><param name="tls-cert-dir" value="' .. env("tls_dir") .. '"/><param name="tls-version" value="tlsv1.2"/><param name="tls-verify-date" value="true"/><param name="tls-verify-policy" value="out"/>'
  end
  -- carriers: sin autenticación SIP; CX comprueba el número marcado y la IP de origen de cada llamada.
  document("configuration", '<configuration name="sofia.conf"><profiles>'
    .. '<profile name="carriers"><gateways>' .. (ask("gateways") or "") .. '</gateways><settings><param name="context" value="carriers"/><param name="sip-port" value="' .. env("carrier_port")
    .. '"/><param name="auth-calls" value="false"/><param name="disable-register" value="true"/><param name="disable-transfer" value="true"/>' .. tls .. common .. "</settings></profile>"
    .. '<profile name="devices"><settings><param name="context" value="lines"/><param name="sip-port" value="' .. env("device_port")
    .. '"/><param name="auth-calls" value="true"/><param name="accept-blind-reg" value="false"/><param name="accept-blind-auth" value="false"/><param name="disable-transfer" value="true"/>'
    .. '<param name="force-register-domain" value="cx"/><param name="force-register-db-domain" value="cx"/><param name="challenge-realm" value="auto_from"/><param name="apply-nat-acl" value="rfc1918.auto"/>'
    .. common .. "</settings></profile></profiles></configuration>")
end

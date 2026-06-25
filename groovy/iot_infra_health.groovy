#!/usr/bin/env groovy
/*
 * Groovy CLI port of ../iot_infra_health.py.
 *
 * Runtime:
 *   - JDK 17
 *   - Groovy 4
 *
 * First execution downloads the pinned SSHJ dependency with Groovy Grape.
 */

@GrabConfig(systemClassLoader=true)
@Grab('com.hierynomus:sshj:0.39.0')
@Grab('org.slf4j:slf4j-nop:2.0.17')

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.xml.XmlParser
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.OpenSSHKnownHosts
import net.schmizz.sshj.transport.verification.PromiscuousVerifier

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class NetconfClientException extends RuntimeException {
    NetconfClientException(String message) {
        super(message)
    }

    NetconfClientException(String message, Throwable cause) {
        super(message, cause)
    }
}

class NetconfSession implements Closeable {
    static final String EOM = ']]>]]>'
    static final String NETCONF_BASE_NS = 'urn:ietf:params:xml:ns:netconf:base:1.0'
    static final List<String> REQUIRED_MODULES = [
        'Cisco-IOS-XE-wireless-access-point-oper',
        'Cisco-IOS-XE-wireless-ble-ltx-oper',
    ]

    final String host
    final int port
    final String username
    final String password
    final int timeoutSeconds
    final boolean hostkeyVerify
    final boolean strictCapabilityValidation

    private SSHClient ssh
    private Session sshSession
    private Object subsystem
    private InputStream input
    private OutputStream output
    private int nextMessageId = 100
    List<String> capabilities = []

    NetconfSession(Map args) {
        this.host = args.host as String
        this.port = args.port as int
        this.username = args.username as String
        this.password = args.password as String
        this.timeoutSeconds = args.timeoutSeconds as int
        this.hostkeyVerify = args.hostkeyVerify as boolean
        this.strictCapabilityValidation = args.strictCapabilityValidation as boolean
    }

    NetconfSession connect() {
        try {
            ssh = new SSHClient()
            ssh.setConnectTimeout(timeoutSeconds * 1000)
            ssh.setTimeout(timeoutSeconds * 1000)
            if (hostkeyVerify) {
                Path knownHosts = Paths.get(System.getProperty('user.home'), '.ssh', 'known_hosts')
                if (!Files.exists(knownHosts)) {
                    throw new NetconfClientException(
                        "Host key verification is enabled, but ${knownHosts} does not exist."
                    )
                }
                ssh.addHostKeyVerifier(new OpenSSHKnownHosts(knownHosts.toFile()))
            } else {
                ssh.addHostKeyVerifier(new PromiscuousVerifier())
            }
            ssh.connect(host, port)
            ssh.authPassword(username, password)
            sshSession = ssh.startSession()
            subsystem = sshSession.startSubsystem('netconf')
            input = subsystem.inputStream
            output = subsystem.outputStream

            writeMessage(clientHello())
            String serverHello = readMessage()
            capabilities = parseCapabilities(serverHello)
            if (strictCapabilityValidation) {
                validateRequiredCapabilities()
            }
            return this
        } catch (NetconfClientException exc) {
            close()
            throw exc
        } catch (Exception exc) {
            close()
            throw new NetconfClientException(
                "NETCONF connection failed for host ${host}:${port}: ${exc.message}",
                exc
            )
        }
    }

    String get(String subtreeFilterXml) {
        int messageId = nextMessageId++
        String rpcXml = """<?xml version="1.0" encoding="UTF-8"?>
<rpc message-id="${messageId}" xmlns="${NETCONF_BASE_NS}">
  <get>
    <filter type="subtree">
${indent(subtreeFilterXml.trim(), 6)}
    </filter>
  </get>
</rpc>"""
        writeMessage(rpcXml)
        String reply = readMessage()
        raiseForRpcError(reply)
        return reply
    }

    private static String clientHello() {
        return """<?xml version="1.0" encoding="UTF-8"?>
<hello xmlns="${NETCONF_BASE_NS}">
  <capabilities>
    <capability>urn:ietf:params:netconf:base:1.0</capability>
  </capabilities>
</hello>"""
    }

    private void writeMessage(String xml) {
        byte[] bytes = (xml.trim() + EOM).getBytes(StandardCharsets.UTF_8)
        output.write(bytes)
        output.flush()
    }

    private String readMessage() {
        byte[] marker = EOM.getBytes(StandardCharsets.UTF_8)
        ByteArrayOutputStream buffer = new ByteArrayOutputStream()
        int matched = 0
        long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L)

        try {
            while (System.currentTimeMillis() < deadline) {
                if (input.available() <= 0) {
                    Thread.sleep(20)
                    continue
                }

                int value = input.read()
                if (value < 0) {
                    break
                }

                buffer.write(value)
                byte current = (byte) value
                if (current == marker[matched]) {
                    matched++
                    if (matched == marker.length) {
                        byte[] payload = buffer.toByteArray()
                        int payloadLength = payload.length - marker.length
                        return new String(payload, 0, payloadLength, StandardCharsets.UTF_8).trim()
                    }
                } else {
                    matched = (current == marker[0]) ? 1 : 0
                }
            }
        } catch (IOException | InterruptedException exc) {
            throw new NetconfClientException(
                "Failed while reading NETCONF response from ${host}: ${exc.message}",
                exc
            )
        }

        throw new NetconfClientException(
            "Timed out waiting for NETCONF response from ${host} after ${timeoutSeconds} seconds."
        )
    }

    private List<String> parseCapabilities(String helloXml) {
        Node root = XmlUtilSupport.parseXml(helloXml)
        return XmlUtilSupport.findAllByLocalName(root, 'capability')
            .collect { Node node -> node.text()?.trim() }
            .findAll { String value -> value }
    }

    private void validateRequiredCapabilities() {
        List<String> missing = REQUIRED_MODULES.findAll { String moduleName ->
            !capabilities.any { String capability -> capability.contains("module=${moduleName}") }
        }
        if (!missing.isEmpty()) {
            String advertisedWireless = capabilities
                .findAll { String capability -> capability.toLowerCase().contains('wireless') || capability.toLowerCase().contains('/wifi/') }
                .collect { String capability -> "  - ${capability}" }
                .join('\n')
            String detail = advertisedWireless ? "\nWireless-adjacent advertised capabilities:\n${advertisedWireless}" : ''
            throw new NetconfClientException(
                "NETCONF target ${host} is missing required Cisco IOS XE wireless module(s): " +
                missing.join(', ') +
                ". Verify this is the expected Catalyst 9800 wireless controller NETCONF endpoint." +
                detail
            )
        }
    }

    private static void raiseForRpcError(String rawXml) {
        Node root = XmlUtilSupport.parseXml(rawXml)
        List<Node> errors = XmlUtilSupport.findAllByLocalName(root, 'rpc-error')
        if (errors.isEmpty()) {
            return
        }

        List<String> messages = errors.collect { Node error ->
            String type = XmlUtilSupport.textOf(error, 'error-type')
            String tag = XmlUtilSupport.textOf(error, 'error-tag')
            String message = XmlUtilSupport.textOf(error, 'error-message')
            [type, tag, message].findAll { it }.join(': ')
        }
        throw new NetconfClientException("NETCONF RPC error: ${messages.join('; ')}")
    }

    private static String indent(String value, int spaces) {
        String prefix = ' ' * spaces
        return value.readLines().collect { String line -> prefix + line }.join('\n')
    }

    @Override
    void close() {
        try {
            subsystem?.close()
        } catch (Exception ignored) {
        }
        try {
            sshSession?.close()
        } catch (Exception ignored) {
        }
        try {
            ssh?.disconnect()
        } catch (Exception ignored) {
        }
    }
}

class XmlUtilSupport {
    static Node parseXml(String rawXml) {
        try {
            XmlParser parser = new XmlParser(false, true)
            parser.setFeature('http://apache.org/xml/features/disallow-doctype-decl', true)
            parser.parseText(rawXml)
        } catch (Exception exc) {
            throw new NetconfClientException("Invalid XML received from NETCONF endpoint: ${exc.message}", exc)
        }
    }

    static List<Node> findAllByLocalName(Node root, String tagName) {
        List<Node> matches = []
        root.depthFirst().each { Object item ->
            if (item instanceof Node && localName(item) == tagName) {
                matches << (Node) item
            }
        }
        matches
    }

    static Node findChild(Node parent, String tagName) {
        if (parent == null) {
            return null
        }
        parent.children().find { Object child ->
            child instanceof Node && localName((Node) child) == tagName
        } as Node
    }

    static Node findNestedChild(Node parent, String... tagNames) {
        Node current = parent
        for (String tagName : tagNames) {
            current = findChild(current, tagName)
            if (current == null) {
                return null
            }
        }
        current
    }

    static String textOf(Node parent, String tagName) {
        Node child = findChild(parent, tagName)
        if (child == null) {
            return null
        }
        String value = child.text()?.trim()
        value ?: null
    }

    static String textAtPath(Node parent, String... tagNames) {
        Node target = findNestedChild(parent, tagNames)
        if (target == null) {
            return null
        }
        String value = target.text()?.trim()
        value ?: null
    }

    static Boolean boolAtPath(Node parent, String... tagNames) {
        String value = textAtPath(parent, tagNames)
        if (value == 'true') {
            return true
        }
        if (value == 'false') {
            return false
        }
        return null
    }

    static Integer intAtPath(Node parent, String... tagNames) {
        String value = textAtPath(parent, tagNames)
        if (value == null) {
            return null
        }
        try {
            return Integer.valueOf(value)
        } catch (NumberFormatException ignored) {
            return null
        }
    }

    static String localName(Node node) {
        Object name = node.name()
        if (name != null && name.metaClass.respondsTo(name, 'getLocalPart')) {
            return name.localPart
        }
        String value = name?.toString() ?: ''
        if (value.contains('}')) {
            return value.substring(value.lastIndexOf('}') + 1)
        }
        if (value.contains(':')) {
            return value.substring(value.lastIndexOf(':') + 1)
        }
        return value
    }

    static Object xmlToObject(Node node) {
        Map attrs = [:]
        node.attributes().each { Object key, Object value ->
            attrs["@${localNameFromObject(key)}"] = parseScalar(value?.toString())
        }

        List<Node> childNodes = node.children().findAll { Object child -> child instanceof Node } as List<Node>
        if (childNodes.isEmpty()) {
            String text = node.text()?.trim()
            if (!attrs.isEmpty()) {
                if (text) {
                    attrs['#text'] = parseScalar(text)
                }
                return attrs
            }
            return text ? parseScalar(text) : (attrs ?: null)
        }

        Map result = [:]
        result.putAll(attrs)
        Map<String, List<Object>> grouped = [:].withDefault { [] }
        childNodes.each { Node child ->
            grouped[localName(child)] << xmlToObject(child)
        }
        grouped.each { String key, List<Object> values ->
            result[key] = values.size() == 1 ? values[0] : values
        }
        String text = node.children()
            .findAll { Object child -> child instanceof String }
            .collect { Object child -> child.toString().trim() }
            .findAll { String value -> value }
            .join(' ')
        if (text) {
            result['#text'] = parseScalar(text)
        }
        return result
    }

    static String localNameFromObject(Object name) {
        if (name != null && name.metaClass.respondsTo(name, 'getLocalPart')) {
            return name.localPart
        }
        String value = name?.toString() ?: ''
        if (value.contains('}')) {
            return value.substring(value.lastIndexOf('}') + 1)
        }
        if (value.contains(':')) {
            return value.substring(value.lastIndexOf(':') + 1)
        }
        return value
    }

    static Object parseScalar(String value) {
        if (value == 'true') {
            return true
        }
        if (value == 'false') {
            return false
        }
        if (value ==~ /-?\d+/) {
            try {
                return Long.valueOf(value)
            } catch (NumberFormatException ignored) {
                return value
            }
        }
        return value
    }
}

class IotInfraHealth {
    static final String YANG_NAMESPACE = 'http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-access-point-oper'
    static final String BLE_LTX_NAMESPACE = 'http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-ble-ltx-oper'
    static final Path SCRIPT_DIR = Paths.get(IotInfraHealth.protectionDomain.codeSource.location.toURI()).parent
    static final Path PROJECT_DIR = SCRIPT_DIR.parent
    static final Path DEFAULT_SITES_FILE = PROJECT_DIR.resolve('sites.json')
    static final Path DEFAULT_RAW_RESPONSE_DIR = PROJECT_DIR.resolve('raw_netconf')

    static final String CAPWAP_FILTER = """
    <access-point-oper-data xmlns="${YANG_NAMESPACE}">
      <capwap-data/>
    </access-point-oper-data>
    """.stripIndent().trim()

    static final String AP_IOX_FILTER = """
    <access-point-oper-data xmlns="${YANG_NAMESPACE}">
      <ap-iox-oper-data/>
    </access-point-oper-data>
    """.stripIndent().trim()

    static final String AP_OPER_FILTER = """
    <access-point-oper-data xmlns="${YANG_NAMESPACE}">
      <oper-data/>
    </access-point-oper-data>
    """.stripIndent().trim()

    static final String LLDP_FILTER = """
    <access-point-oper-data xmlns="${YANG_NAMESPACE}">
      <lldp-neigh/>
    </access-point-oper-data>
    """.stripIndent().trim()

    static final String BLE_LTX_FILTER = """
    <ble-ltx-oper-data xmlns="${BLE_LTX_NAMESPACE}">
      <ble-ltx-ap/>
    </ble-ltx-oper-data>
    """.stripIndent().trim()

    static final Set<String> VALID_IOT_MODES = ['scan', 'transmit', 'dual'] as Set
    static final Set<String> VALID_GATEWAY_TYPES = ['base', 'advanced'] as Set
    static final Map<String, String> GATEWAY_MODE_BY_TYPE = [
        advanced: 'ble-mode-iox',
        base: 'ble-mode-native',
    ]

    static int run(String[] rawArgs) {
        try {
            Map args = parseArgs(rawArgs as List<String>)
            if (args.help) {
                printHelp()
                return 0
            }

            Map siteInventory = loadSiteInventory(args.sitesFile as Path)
            List credentials = loadCredentials(siteInventory)
            List<Map> selectedSites = selectSites(siteInventory, args.siteIds as List<String>)
            if (args.saveRawResponses || args.saveRawResponsesJson) {
                prepareRawResponseDir(args.rawResponseDir as Path)
            }
            String rawResponseFormat = args.saveRawResponsesJson ? 'json' : 'xml'
            List<Map> apRecords = collectApHealth(
                selectedSites,
                credentials[0] as String,
                credentials[1] as String,
                args.saveRawResponses as boolean,
                args.saveRawResponsesJson as boolean,
                rawResponseFormat,
                args.rawResponseDir as Path,
                (siteInventory.defaults ?: [:]) as Map,
                args.useIpDirectly as boolean,
                args.strictCapabilityValidation as boolean
            )
            Map summary = buildPollSummary(apRecords, selectedSites)
            Map output = [summary: summary, aps: apRecords]
            println JsonOutput.prettyPrint(JsonOutput.toJson(sortJson(output)))
            return 0
        } catch (FileNotFoundException | IllegalArgumentException | NetconfClientException exc) {
            System.err.println("ERROR: ${exc.message}")
            return 1
        }
    }

    static Map parseArgs(List<String> rawArgs) {
        Map args = [
            sitesFile: DEFAULT_SITES_FILE,
            siteIds: [],
            saveRawResponses: false,
            saveRawResponsesJson: false,
            useIpDirectly: false,
            rawResponseDir: DEFAULT_RAW_RESPONSE_DIR,
            strictCapabilityValidation: false,
            help: false,
        ]

        int index = 0
        while (index < rawArgs.size()) {
            String token = rawArgs[index]
            switch (token) {
                case '--help':
                case '-h':
                    args.help = true
                    index++
                    break
                case '--sites-file':
                    index = requireValue(rawArgs, index, token)
                    args.sitesFile = Paths.get(rawArgs[index])
                    index++
                    break
                case '--site-id':
                    index = requireValue(rawArgs, index, token)
                    args.siteIds << rawArgs[index]
                    index++
                    break
                case '--save-raw-responses':
                    args.saveRawResponses = true
                    index++
                    break
                case '--save-raw-responses-json':
                    args.saveRawResponsesJson = true
                    index++
                    break
                case '--use-ip-directly':
                    args.useIpDirectly = true
                    index++
                    break
                case '--raw-response-dir':
                    index = requireValue(rawArgs, index, token)
                    args.rawResponseDir = Paths.get(rawArgs[index])
                    index++
                    break
                case '--strict-capability-validation':
                    args.strictCapabilityValidation = true
                    index++
                    break
                default:
                    throw new IllegalArgumentException("Unknown argument: ${token}")
            }
        }

        if (args.saveRawResponses && args.saveRawResponsesJson) {
            throw new IllegalArgumentException(
                'Use only one of --save-raw-responses or --save-raw-responses-json.'
            )
        }
        return args
    }

    static int requireValue(List<String> rawArgs, int index, String optionName) {
        int valueIndex = index + 1
        if (valueIndex >= rawArgs.size() || rawArgs[valueIndex].startsWith('--')) {
            throw new IllegalArgumentException("${optionName} requires a value.")
        }
        return valueIndex
    }

    static void printHelp() {
        println """Collect AP health data from Cisco IOS XE wireless NETCONF YANG responses.

Usage:
  groovy groovy/iot_infra_health.groovy [options]

Options:
  --sites-file PATH             Path to site inventory JSON. Default: ${DEFAULT_SITES_FILE}
  --site-id ID                  Optional site_id filter. Repeat to target multiple sites.
  --save-raw-responses          Save raw NETCONF XML responses.
  --save-raw-responses-json     Save converted NETCONF responses as pretty JSON.
  --use-ip-directly             Connect to the configured WLC IP instead of hostname.
  --raw-response-dir PATH       Directory for saved raw responses. Default: ${DEFAULT_RAW_RESPONSE_DIR}
  --strict-capability-validation
                                Fail if native Cisco wireless modules are absent from hello capabilities.
  -h, --help                    Show this help.
"""
    }

    static void prepareRawResponseDir(Path path) {
        Files.createDirectories(path)
        Files.newDirectoryStream(path).withCloseable { stream ->
            stream.each { Path filePath ->
                String name = filePath.fileName.toString()
                if (name.endsWith('.xml') || name.endsWith('.json')) {
                    Files.delete(filePath)
                }
            }
        }
    }

    static Map loadSiteInventory(Path path) {
        if (!Files.exists(path)) {
            throw new FileNotFoundException("Site inventory file not found: ${path}")
        }
        try {
            return new JsonSlurper().parse(path.toFile()) as Map
        } catch (groovy.json.JsonException exc) {
            String message = exc.message?.readLines()?.first() ?: exc.class.simpleName
            throw new IllegalArgumentException("Invalid JSON in site inventory file ${path}: ${message}", exc)
        }
    }

    static List<String> loadCredentials(Map siteInventory) {
        Map credentials = (siteInventory.credentials ?: [:]) as Map
        String usernameEnv = credentials.username_env
        String passwordEnv = credentials.password_env
        if (!usernameEnv || !passwordEnv) {
            throw new IllegalArgumentException('Missing credential env var names in sites.json.')
        }

        String username = System.getenv(usernameEnv)
        String password = System.getenv(passwordEnv)
        if (!username || !password) {
            throw new IllegalArgumentException(
                "Missing NETCONF credentials in environment variables '${usernameEnv}' and/or '${passwordEnv}'."
            )
        }
        [username, password]
    }

    static List<Map> selectSites(Map siteInventory, List<String> requestedSiteIds) {
        List<Map> sites = (siteInventory.sites ?: []) as List<Map>
        if (!requestedSiteIds) {
            return sites
        }

        Set<String> requested = requestedSiteIds as Set<String>
        List<Map> selected = sites.findAll { Map site -> requested.contains(site.site_id as String) }
        Set<String> found = selected.collect { Map site -> site.site_id as String } as Set<String>
        Set<String> missing = requested - found
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Unknown site_id value(s): ${missing.sort().join(', ')}")
        }
        selected
    }

    static List<Map> collectApHealth(
        List<Map> sites,
        String username,
        String password,
        boolean saveRawResponses,
        boolean saveRawResponsesJson,
        String rawResponseFormat,
        Path rawResponseDir,
        Map defaults,
        boolean useIpDirectly,
        boolean strictCapabilityValidation
    ) {
        List<Map> records = []
        sites.each { Map site ->
            records.addAll(collectSiteApHealth(
                site,
                username,
                password,
                saveRawResponses,
                saveRawResponsesJson,
                rawResponseFormat,
                rawResponseDir,
                defaults,
                useIpDirectly,
                strictCapabilityValidation
            ))
        }
        records
    }

    static List<Map> collectSiteApHealth(
        Map site,
        String username,
        String password,
        boolean saveRawResponses,
        boolean saveRawResponsesJson,
        String rawResponseFormat,
        Path rawResponseDir,
        Map defaults,
        boolean useIpDirectly,
        boolean strictCapabilityValidation
    ) {
        Map wlc = (site.wlc ?: [:]) as Map
        String host = useIpDirectly ? wlc.ip : (wlc.hostname ?: wlc.ip)
        if (!host) {
            throw new IllegalArgumentException("Site ${site.site_id ?: '<unknown>'} is missing WLC host data.")
        }

        int port = asInteger(wlc.port ?: defaults.netconf_port ?: 830)
        int timeout = asInteger(defaults.netconf_timeout_seconds ?: 30)
        boolean hostkeyVerify = asBoolean(defaults.hostkey_verify ?: false)

        String capwapXml
        String ioxXml
        String operXml
        String lldpXml
        String bleLtxXml

        new NetconfSession(
            host: host,
            port: port,
            username: username,
            password: password,
            timeoutSeconds: timeout,
            hostkeyVerify: hostkeyVerify,
            strictCapabilityValidation: strictCapabilityValidation
        ).withCloseable { NetconfSession session ->
            session.connect()
            capwapXml = session.get(CAPWAP_FILTER)
            saveRawIfRequested(
                saveRawResponses || saveRawResponsesJson,
                capwapXml,
                host,
                rawResponseDir,
                'Cisco-IOS-XE-wireless-access-point-oper__capwap-data',
                rawResponseFormat
            )

            ioxXml = session.get(AP_IOX_FILTER)
            saveRawIfRequested(
                saveRawResponses || saveRawResponsesJson,
                ioxXml,
                host,
                rawResponseDir,
                'Cisco-IOS-XE-wireless-access-point-oper__ap-iox-oper-data',
                rawResponseFormat
            )

            operXml = session.get(AP_OPER_FILTER)
            saveRawIfRequested(
                saveRawResponses || saveRawResponsesJson,
                operXml,
                host,
                rawResponseDir,
                'Cisco-IOS-XE-wireless-access-point-oper__oper-data',
                rawResponseFormat
            )

            lldpXml = session.get(LLDP_FILTER)
            saveRawIfRequested(
                saveRawResponses || saveRawResponsesJson,
                lldpXml,
                host,
                rawResponseDir,
                'Cisco-IOS-XE-wireless-access-point-oper__lldp-neigh',
                rawResponseFormat
            )

            bleLtxXml = session.get(BLE_LTX_FILTER)
            saveRawIfRequested(
                saveRawResponses || saveRawResponsesJson,
                bleLtxXml,
                host,
                rawResponseDir,
                'Cisco-IOS-XE-wireless-ble-ltx-oper__ble-ltx-oper-data',
                rawResponseFormat
            )
        }

        Map capwapData = parseCapwapData(capwapXml)
        Map ioxData = parseApIoxOperData(ioxXml)
        Map operData = parseApOperData(operXml)
        Map lldpData = parseLldpOperData(lldpXml)
        Map bleLtxData = parseBleLtxOperData(bleLtxXml)

        String siteIotMode = normalizeSiteIotMode(site)
        String siteGatewayType = normalizeSiteGatewayType(site)
        Map beaconPolicy = normalizeSiteBeaconPolicy(site, siteIotMode)

        Set<String> apKeys = [] as Set
        apKeys.addAll(capwapData.keySet())
        apKeys.addAll(ioxData.keySet())
        apKeys.addAll(operData.keySet())
        apKeys.addAll(lldpData.keySet())
        apKeys.addAll(bleLtxData.keySet())

        List<Map> apRecords = apKeys.sort().collect { String apKey ->
            Map ap = [
                wlc_hostname: wlc.hostname,
                wlc_ip: wlc.ip,
                netconf_target: host,
                wtp_mac: apKey,
            ]
            ap.putAll((capwapData[apKey] ?: [:]) as Map)
            ap.putAll((ioxData[apKey] ?: [:]) as Map)
            ap.putAll((operData[apKey] ?: [:]) as Map)
            ap.putAll((lldpData[apKey] ?: [:]) as Map)
            ap.iot_state = buildIotState(siteIotMode, siteGatewayType, beaconPolicy, (bleLtxData[apKey] ?: [:]) as Map)
            ap
        }
        apRecords.sort { Map left, Map right ->
            (left.name ?: left.wtp_mac ?: '') <=> (right.name ?: right.wtp_mac ?: '')
        }
    }

    static void saveRawIfRequested(
        boolean saveRaw,
        String rawXml,
        String host,
        Path rawResponseDir,
        String rawResponseLabel,
        String rawResponseFormat
    ) {
        if (!saveRaw) {
            return
        }
        Files.createDirectories(rawResponseDir)
        String safeHost = slugify(host)
        String safeLabel = slugify(rawResponseLabel)
        String normalizedFormat = rawResponseFormat.trim().toLowerCase()
        if (normalizedFormat == 'xml') {
            Files.writeString(rawResponseDir.resolve("${safeHost}__${safeLabel}.xml"), rawXml, StandardCharsets.UTF_8)
        } else if (normalizedFormat == 'json') {
            Node root = XmlUtilSupport.parseXml(rawXml)
            Map payload = [(XmlUtilSupport.localName(root)): XmlUtilSupport.xmlToObject(root)]
            String json = JsonOutput.prettyPrint(JsonOutput.toJson(payload))
            Files.writeString(rawResponseDir.resolve("${safeHost}__${safeLabel}.json"), json, StandardCharsets.UTF_8)
        } else {
            throw new NetconfClientException("Unsupported raw response format: ${rawResponseFormat}")
        }
    }

    static Map parseCapwapData(String rawXml) {
        Node root = XmlUtilSupport.parseXml(rawXml)
        Map records = [:]
        XmlUtilSupport.findAllByLocalName(root, 'capwap-data').each { Node item ->
            String wtpMac = normalizeMac(XmlUtilSupport.textOf(item, 'wtp-mac'))
            if (!wtpMac) {
                return
            }

            Node deviceDetail = XmlUtilSupport.findChild(item, 'device-detail')
            Node staticInfo = XmlUtilSupport.findChild(deviceDetail, 'static-info')
            Node boardData = XmlUtilSupport.findChild(staticInfo, 'board-data')
            records[wtpMac] = [
                name: XmlUtilSupport.textOf(item, 'name'),
                ip_addr: XmlUtilSupport.textOf(item, 'wtp-ip') ?: XmlUtilSupport.textOf(item, 'ip-addr'),
                serial_number: XmlUtilSupport.textOf(boardData, 'wtp-serial-num'),
            ]
        }
        records
    }

    static Map parseApIoxOperData(String rawXml) {
        Node root = XmlUtilSupport.parseXml(rawXml)
        Map records = [:]
        XmlUtilSupport.findAllByLocalName(root, 'ap-iox-oper-data').each { Node item ->
            String apMac = normalizeMac(XmlUtilSupport.textOf(item, 'ap-mac'))
            if (!apMac) {
                return
            }
            records[apMac] = [
                ap_mac: apMac,
                apphost_state: XmlUtilSupport.textOf(item, 'apphost-state'),
            ]
        }
        records
    }

    static Map parseApOperData(String rawXml) {
        Node root = XmlUtilSupport.parseXml(rawXml)
        Map records = [:]
        XmlUtilSupport.findAllByLocalName(root, 'oper-data').each { Node item ->
            String wtpMac = normalizeMac(XmlUtilSupport.textOf(item, 'wtp-mac'))
            if (!wtpMac) {
                return
            }

            Node apDnaData = XmlUtilSupport.findChild(item, 'ap-dna-data')
            records[wtpMac] = [
                grpc_status: XmlUtilSupport.textOf(apDnaData, 'grpc-status'),
                boot_time: XmlUtilSupport.textOf(XmlUtilSupport.findChild(item, 'ap-time-info'), 'boot-time'),
            ]
        }
        records
    }

    static Map parseLldpOperData(String rawXml) {
        Node root = XmlUtilSupport.parseXml(rawXml)
        Map<String, List<Map>> groupedNeighbors = [:].withDefault { [] }
        XmlUtilSupport.findAllByLocalName(root, 'lldp-neigh').each { Node item ->
            String wtpMac = normalizeMac(XmlUtilSupport.textOf(item, 'wtp-mac'))
            if (!wtpMac) {
                return
            }

            groupedNeighbors[wtpMac] << [
                port_id: XmlUtilSupport.textOf(item, 'port-id'),
                system_name: XmlUtilSupport.textOf(item, 'system-name'),
                mgmt_addr: XmlUtilSupport.textOf(item, 'mgmt-addr'),
            ]
        }

        Map records = [:]
        groupedNeighbors.each { String wtpMac, List<Map> neighbors ->
            records[wtpMac] = [lldp_neighbors: neighbors]
        }
        records
    }

    static Map parseBleLtxOperData(String rawXml) {
        Node root = XmlUtilSupport.parseXml(rawXml)
        Map records = [:]
        XmlUtilSupport.findAllByLocalName(root, 'ble-ltx-ap').each { Node item ->
            String apMac = normalizeMac(XmlUtilSupport.textOf(item, 'ap-mac'))
            if (!apMac) {
                return
            }

            records[apMac] = [
                admin_state: XmlUtilSupport.textAtPath(item, 'admin', 'state'),
                device_state: XmlUtilSupport.textAtPath(item, 'device-status', 'state'),
                active_profile: XmlUtilSupport.textAtPath(item, 'host-data', 'active-profile'),
                feature: XmlUtilSupport.textAtPath(item, 'feature-mode', 'feature'),
                gateway_mode: XmlUtilSupport.textAtPath(item, 'feature-mode', 'mode'),
                scan_valid: XmlUtilSupport.boolAtPath(item, 'scan-config', 'report', 'valid'),
                scan_state: XmlUtilSupport.textAtPath(item, 'scan-config', 'state'),
                scan_interval_sec: XmlUtilSupport.intAtPath(item, 'scan-config', 'interval-sec'),
                scan_window_msec: XmlUtilSupport.intAtPath(item, 'scan-config', 'window-msec'),
                scan_max_value: XmlUtilSupport.intAtPath(item, 'scan-config', 'max-value'),
                scan_filter: XmlUtilSupport.textAtPath(item, 'scan-config', 'filter'),
                ibeacon_valid: XmlUtilSupport.boolAtPath(item, 'profile-ibeacon', 'report', 'valid'),
                ibeacon_uuid: XmlUtilSupport.textAtPath(item, 'profile-ibeacon', 'uuid'),
                ibeacon_major: XmlUtilSupport.intAtPath(item, 'profile-ibeacon', 'major'),
                ibeacon_minor: XmlUtilSupport.intAtPath(item, 'profile-ibeacon', 'minor'),
                ibeacon_tx_power: XmlUtilSupport.intAtPath(item, 'profile-ibeacon', 'tx-power'),
                ibeacon_frequency_msec: XmlUtilSupport.intAtPath(item, 'profile-ibeacon', 'frequency-msec'),
                ibeacon_adv_tx_power: XmlUtilSupport.intAtPath(item, 'profile-ibeacon', 'adv-tx-power'),
            ]
        }
        records
    }

    static Map buildIotState(String expectedMode, String expectedGatewayType, Map beaconPolicy, Map bleLtxEntry) {
        String expectedGatewayMode = GATEWAY_MODE_BY_TYPE[expectedGatewayType]

        String adminState = bleLtxEntry.admin_state
        String deviceState = bleLtxEntry.device_state
        String gatewayMode = bleLtxEntry.gateway_mode
        String activeProfile = bleLtxEntry.active_profile

        String scanState = bleLtxEntry.scan_state
        Boolean scanValid = bleLtxEntry.scan_valid as Boolean
        Boolean ibeaconValid = bleLtxEntry.ibeacon_valid as Boolean
        String ibeaconUuid = bleLtxEntry.ibeacon_uuid
        Integer ibeaconTxPower = bleLtxEntry.ibeacon_tx_power as Integer
        Integer ibeaconFrequencyMsec = bleLtxEntry.ibeacon_frequency_msec as Integer

        boolean deviceOk = deviceState == 'ble-dev-state-open'
        boolean adminOk = adminState == 'ble-admin-state-on'
        boolean gatewayModeOk = gatewayMode == expectedGatewayMode

        boolean scanRequired = expectedMode in ['scan', 'dual']
        boolean beaconRequired = beaconPolicy.enabled as boolean

        Boolean scanOk = null
        if (scanRequired) {
            scanOk = (
                scanValid == true &&
                scanState == 'ble-scan-state-on' &&
                bleLtxEntry.scan_interval_sec != null &&
                bleLtxEntry.scan_window_msec != null &&
                bleLtxEntry.scan_max_value != null
            )
        }

        Boolean beaconOk = null
        if (beaconRequired) {
            beaconOk = (
                ibeaconValid == true &&
                activeProfile == 'ble-profile-ibeacon' &&
                ibeaconUuid == beaconPolicy.uuid &&
                bleLtxEntry.ibeacon_major != null &&
                bleLtxEntry.ibeacon_minor != null &&
                (beaconPolicy.allowed_tx_power as List).contains(ibeaconTxPower) &&
                (beaconPolicy.allowed_interval_msec as List).contains(ibeaconFrequencyMsec)
            )
        }

        List<Boolean> requiredChecks = [adminOk, deviceOk, gatewayModeOk]
        if (scanOk != null) {
            requiredChecks << scanOk
        }
        if (beaconOk != null) {
            requiredChecks << beaconOk
        }

        [
            expected_mode: expectedMode,
            expected_gateway_type: expectedGatewayType,
            beacon_enabled: beaconPolicy.enabled,
            admin_state: adminState,
            device_state: deviceState,
            feature: bleLtxEntry.feature,
            gateway_mode: gatewayMode,
            active_profile: activeProfile,
            scan: [
                state: scanState,
                interval_sec: bleLtxEntry.scan_interval_sec,
                window_msec: bleLtxEntry.scan_window_msec,
                max_value: bleLtxEntry.scan_max_value,
                filter: bleLtxEntry.scan_filter,
            ],
            ibeacon: [
                uuid: ibeaconUuid,
                major: bleLtxEntry.ibeacon_major,
                minor: bleLtxEntry.ibeacon_minor,
                tx_power: bleLtxEntry.ibeacon_tx_power,
                frequency_msec: bleLtxEntry.ibeacon_frequency_msec,
                adv_tx_power: bleLtxEntry.ibeacon_adv_tx_power,
            ],
            checks: [
                admin_ok: adminOk,
                device_ok: deviceOk,
                gateway_mode_ok: gatewayModeOk,
                scan_ok: scanOk,
                beacon_ok: beaconOk,
                overall_ok: requiredChecks.every { Boolean value -> value },
            ],
        ]
    }

    static Map buildPollSummary(List<Map> apRecords, List<Map> selectedSites) {
        int totalAps = apRecords.size()
        List<String> gatewayModeIssueSerials = collectSerialsForCheck(apRecords, 'gateway_mode_ok', false)
        List<String> beaconIssueSerials = collectSerialsForCheck(apRecords, 'beacon_ok', false)
        List<String> adminStateDownSerials = collectSerialsForAdminState(apRecords, 'ble-admin-state-on')

        Map summary = [
            site_count: selectedSites.size(),
            total_aps: totalAps,
            healthy_aps: countMatching(apRecords, 'overall_ok'),
            unhealthy_aps: totalAps - countMatching(apRecords, 'overall_ok'),
            admin_ok_aps: countMatching(apRecords, 'admin_ok'),
            device_ok_aps: countMatching(apRecords, 'device_ok'),
            gateway_mode_ok_aps: countMatching(apRecords, 'gateway_mode_ok'),
            scan_ok_aps: countMatching(apRecords, 'scan_ok'),
            beacon_ok_aps: countMatching(apRecords, 'beacon_ok'),
            gateway_mode_issue_serials: gatewayModeIssueSerials,
            beacon_issue_serials: beaconIssueSerials,
            admin_state_down_serials: adminStateDownSerials,
        ]

        if (selectedSites.size() == 1) {
            summary.expected_mode = normalizeSiteIotMode(selectedSites[0])
            summary.expected_gateway_type = normalizeSiteGatewayType(selectedSites[0])
        }
        summary
    }

    static int countMatching(List<Map> apRecords, String checkName) {
        apRecords.count { Map ap -> ap.iot_state?.checks?.get(checkName) == true }
    }

    static List<String> collectSerialsForCheck(List<Map> apRecords, String checkName, boolean expectedValue) {
        apRecords
            .findAll { Map ap -> ap.serial_number && ap.iot_state?.checks?.get(checkName) == expectedValue }
            .collect { Map ap -> ap.serial_number as String }
            .sort()
    }

    static List<String> collectSerialsForAdminState(List<Map> apRecords, String expectedState) {
        apRecords
            .findAll { Map ap -> ap.serial_number && ap.iot_state?.admin_state != expectedState }
            .collect { Map ap -> ap.serial_number as String }
            .sort()
    }

    static String normalizeSiteIotMode(Map site) {
        String value = (site.iot_mode ?: 'dual').toString().trim().toLowerCase()
        if (!VALID_IOT_MODES.contains(value)) {
            throw new IllegalArgumentException("Invalid iot_mode '${value}' for site ${site.site_id ?: '<unknown>'}.")
        }
        value
    }

    static String normalizeSiteGatewayType(Map site) {
        String value = (site.gateway_type ?: 'advanced').toString().trim().toLowerCase()
        if (!VALID_GATEWAY_TYPES.contains(value)) {
            throw new IllegalArgumentException("Invalid gateway_type '${value}' for site ${site.site_id ?: '<unknown>'}.")
        }
        value
    }

    static Map normalizeSiteBeaconPolicy(Map site, String siteIotMode) {
        Object beaconObject = site.beacon
        if (!(beaconObject instanceof Map)) {
            throw new IllegalArgumentException(
                "Missing required beacon configuration for site ${site.site_id ?: '<unknown>'}."
            )
        }
        Map beacon = beaconObject as Map

        if (!beacon.containsKey('enabled') || !(beacon.enabled instanceof Boolean)) {
            throw new IllegalArgumentException(
                "Beacon configuration must include boolean enabled for site ${site.site_id ?: '<unknown>'}."
            )
        }

        boolean enabled = beacon.enabled as boolean
        if (siteIotMode == 'scan' && enabled) {
            throw new IllegalArgumentException(
                "Site ${site.site_id ?: '<unknown>'} has iot_mode='scan' but beacon.enabled=true."
            )
        }
        if ((siteIotMode in ['transmit', 'dual']) && !enabled) {
            throw new IllegalArgumentException(
                "Site ${site.site_id ?: '<unknown>'} has iot_mode requiring beacon transmit but beacon.enabled=false."
            )
        }

        if (!enabled) {
            return [
                enabled: false,
                uuid: null,
                allowed_tx_power: [],
                allowed_interval_msec: [],
            ]
        }

        String uuid = (beacon.uuid ?: '').toString().trim()
        List<Integer> allowedTxPower = normalizeIntList(beacon.allowed_tx_power, 'allowed_tx_power', site.site_id ?: '<unknown>')
        List<Integer> allowedIntervalMsec = normalizeIntList(
            beacon.allowed_interval_msec,
            'allowed_interval_msec',
            site.site_id ?: '<unknown>'
        )

        if (!uuid) {
            throw new IllegalArgumentException(
                "Beacon UUID is required when beacon.enabled=true for site ${site.site_id ?: '<unknown>'}."
            )
        }

        [
            enabled: true,
            uuid: uuid,
            allowed_tx_power: allowedTxPower,
            allowed_interval_msec: allowedIntervalMsec,
        ]
    }

    static List<Integer> normalizeIntList(Object values, String fieldName, String siteId) {
        if (!(values instanceof List) || values.isEmpty()) {
            throw new IllegalArgumentException(
                "Beacon field '${fieldName}' must be a non-empty list for site ${siteId}."
            )
        }

        values.collect { Object value ->
            if (value instanceof Boolean) {
                throw new IllegalArgumentException(
                    "Beacon field '${fieldName}' must contain integers for site ${siteId}."
                )
            }
            try {
                return Integer.valueOf(value.toString())
            } catch (Exception ignored) {
                throw new IllegalArgumentException(
                    "Beacon field '${fieldName}' must contain integers for site ${siteId}."
                )
            }
        }
    }

    static String normalizeMac(String rawMac) {
        rawMac ? rawMac.trim().toLowerCase() : null
    }

    static int asInteger(Object value) {
        Integer.valueOf(value.toString())
    }

    static boolean asBoolean(Object value) {
        if (value instanceof Boolean) {
            return value
        }
        value.toString().toLowerCase() == 'true'
    }

    static String slugify(String value) {
        String slug = value.replaceAll(/[^A-Za-z0-9_.-]+/, '-').replaceAll(/^-+|-+$/, '')
        slug ?: 'device'
    }

    static Object sortJson(Object value) {
        if (value instanceof Map) {
            TreeMap sorted = new TreeMap()
            value.each { Object key, Object innerValue ->
                sorted[key.toString()] = sortJson(innerValue)
            }
            return sorted
        }
        if (value instanceof List) {
            return value.collect { Object item -> sortJson(item) }
        }
        return value
    }
}

System.exit(IotInfraHealth.run(args))

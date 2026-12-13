package com.v2ray.ang.core

import android.content.Context
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreOutboundBuilderTest.Companion.DEFAULT_DECOY222
import com.v2ray.ang.core.CoreOutboundBuilderTest.Companion.withDecoy222Settings
import com.v2ray.ang.dto.CoreConfigContext
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BalancerStrategyType
import com.v2ray.ang.enums.CoreResolvedType
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.JsonUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.mockito.MockMakers
import org.mockito.Mockito
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class CoreConfigManagerTest {

    /** [profile] as it is stored, under its name. */
    private fun stored(profile: ProfileItem) = ProfileEntry(profile.remarks, profile)

    private fun socks(address: String, port: Int) = V2rayConfig.OutboundBean(
        protocol = "socks",
        settings = V2rayConfig.OutboundBean.OutSettingsBean(address = address, port = port),
    )

    @Test
    fun aProfileNamedExitNodeCannotRouteBesideAnAetherCore() {
        val warp = ProfileItem.create(EConfigType.AETHER).apply { remarks = "warp"; aetherProtocol = "wg" }
        val named = ProfileItem.create(EConfigType.VLESS).apply { remarks = AppConfig.TAG_EXIT_NODE; server = "1.2.3.4"; serverPort = "443" }
        val outbounds = listOf(
            CoreConfigContext.ResolvedOutbound(AppConfig.TAG_PROXY, stored(warp), listOf(stored(warp)), CoreResolvedType.NORMAL),
            CoreConfigContext.ResolvedOutbound(AppConfig.TAG_EXIT_NODE, stored(named), listOf(stored(named)), CoreResolvedType.NORMAL),
        )
        assertTrue(CoreConfigManager.takesExitNodeName(AetherDependency.of(outbounds), outbounds))
        // Without an Aether core the name is nobody's.
        assertFalse(CoreConfigManager.takesExitNodeName(AetherDependency.None, outbounds))
        assertFalse(CoreConfigManager.takesExitNodeName(AetherDependency.of(outbounds.take(1)), outbounds.take(1)))
    }

    @Test
    fun aConfigurationWhoseMainServerProducedNoOutboundIsRefusedRatherThanRunDirect() {
        fun config(vararg tags: String, balancer: String? = null) = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(V2rayConfig.InboundBean(tag = "socks", port = 10808, protocol = "socks")),
            outbounds = ArrayList(tags.map { V2rayConfig.OutboundBean(tag = it, protocol = if (it == AppConfig.TAG_DIRECT) "freedom" else "vless") }),
            routing = V2rayConfig.RoutingBean(
                domainStrategy = "AsIs",
                rules = arrayListOf(),
                balancers = balancer?.let { listOf(V2rayConfig.RoutingBean.BalancerBean(tag = it, selector = listOf("${AppConfig.TAG_PROXY}-"))) },
            ),
        )
        // The main server's outbound was skipped: what is left would send everything out directly.
        assertTrue(CoreConfigManager.lacksMainOutbound(config(AppConfig.TAG_DIRECT, "block")))
        // Nor does the policy group of a routing target stand in for it.
        assertTrue(
            CoreConfigManager.lacksMainOutbound(
                config(AppConfig.TAG_DIRECT, "proxy-germany-1-a", balancer = "${AppConfig.TAG_BALANCER_PRE}-germany")
            )
        )
        // The main server's outbound, or the balancer of a policy group that is the main server.
        assertFalse(CoreConfigManager.lacksMainOutbound(config(AppConfig.TAG_PROXY, AppConfig.TAG_DIRECT, "block")))
        assertFalse(CoreConfigManager.lacksMainOutbound(config("proxy-proxy-1-a", AppConfig.TAG_DIRECT, balancer = AppConfig.TAG_BALANCER)))
    }

    @Test
    fun aRuleWhoseTargetWasNotBuiltIsNamedForTheSessionToBeRefused() {
        fun config(vararg tags: String, rules: List<V2rayConfig.RoutingBean.RulesBean>) = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(V2rayConfig.InboundBean(tag = "socks", port = 10808, protocol = "socks")),
            outbounds = ArrayList(tags.map { V2rayConfig.OutboundBean(tag = it, protocol = "vless") }),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = ArrayList(rules)),
        )
        fun rule(outboundTag: String? = null, balancerTag: String? = null) =
            V2rayConfig.RoutingBean.RulesBean(domain = listOf("example.com"), outboundTag = outboundTag, balancerTag = balancerTag)

        // A rule to a profile that was built, to a built-in outbound, or to the balancer of a group has its way out.
        val built = listOf(rule("germany"), rule(AppConfig.TAG_DIRECT), rule(AppConfig.TAG_BLOCKED), rule(AppConfig.TAG_PROXY), rule(balancerTag = "balancer-group"))
        assertNull(CoreConfigManager.unbuiltRoutingTarget(config(AppConfig.TAG_PROXY, "germany", rules = built)))
        // One to a profile that was not built is named, the first of them.
        val unbuilt = listOf(rule(AppConfig.TAG_DIRECT), rule("routed chain"), rule("france"))
        assertEquals("routed chain", CoreConfigManager.unbuiltRoutingTarget(config(AppConfig.TAG_PROXY, rules = unbuilt)))
    }

    @Test
    fun aGroupFallbackThatWasNotBuiltIsNamedForTheSessionToBeRefused() {
        fun config(vararg tags: String, fallbacks: List<String?>?) = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(V2rayConfig.InboundBean(tag = "socks", port = 10808, protocol = "socks")),
            outbounds = ArrayList(tags.map { V2rayConfig.OutboundBean(tag = it, protocol = "vless") }),
            routing = V2rayConfig.RoutingBean(
                domainStrategy = "AsIs",
                rules = arrayListOf(),
                balancers = fallbacks?.mapIndexed { index, fallback ->
                    V2rayConfig.RoutingBean.BalancerBean(tag = "balancer-$index", selector = listOf("proxy-$index-"), fallbackTag = fallback)
                },
            ),
        )

        // Groups that fall back to a profile that was built, to their first member, to a built-in outbound, or to none.
        val built = listOf("exit", "proxy-1-1-a", AppConfig.TAG_DIRECT, AppConfig.TAG_BLOCKED, null)
        assertNull(CoreConfigManager.unbuiltGroupFallback(config(AppConfig.TAG_PROXY, "exit", "proxy-1-1-a", fallbacks = built)))
        // No group at all.
        assertNull(CoreConfigManager.unbuiltGroupFallback(config(AppConfig.TAG_PROXY, fallbacks = null)))
        // One that falls back to a profile that was not built is named, the first of them.
        val unbuilt = listOf("exit", "fb chain", "france")
        assertEquals("fb chain", CoreConfigManager.unbuiltGroupFallback(config(AppConfig.TAG_PROXY, "exit", fallbacks = unbuilt)))
        // A rule's target is not a fallback: the rules are looked at apart, see unbuiltRoutingTarget.
        assertNull(CoreConfigManager.unbuiltRoutingTarget(config(AppConfig.TAG_PROXY, "exit", fallbacks = unbuilt)))
    }

    @Test
    fun aProxyChainIsBuiltWholeOrNotAtAll() {
        val entry = ProfileItem.create(EConfigType.VLESS).apply { remarks = "entry" }
        val middle = ProfileItem.create(EConfigType.VLESS).apply { remarks = "middle" }
        val exit = ProfileItem.create(EConfigType.VLESS).apply { remarks = "exit" }
        val build = { profile: ProfileItem -> V2rayConfig.OutboundBean(tag = profile.remarks, protocol = "vless") }

        val whole = CoreConfigManager.chainHops(listOf(entry, middle, exit), build)
        assertEquals(listOf("entry", "middle", "exit"), whole?.map { it.second.tag })
        assertEquals(listOf(entry, middle, exit), whole?.map { it.first })
        // A hop that builds no outbound, wherever it stands, leaves no chain rather than a shorter one.
        for (broken in listOf(entry, middle, exit)) {
            assertNull(CoreConfigManager.chainHops(listOf(entry, middle, exit)) { profile -> build(profile).takeUnless { profile === broken } })
        }
        assertNull(CoreConfigManager.chainHops(emptyList(), build))
    }

    @Test
    fun onlyTheLastChainHopKeepsTheGlobalDecoy222DialMode() = withDecoy222Settings {
        fun tlsHop(name: String, mode: String? = null) = ProfileItem.create(EConfigType.VLESS).apply {
            remarks = name
            network = "tcp"
            server = "192.0.2.1"
            serverPort = "443"
            security = AppConfig.TLS
            sni = "example.com"
            dialMode = mode
        }
        // Also test a profile dialMode identical to the global one. It must not be stripped.
        for (own in listOf(null, DEFAULT_DECOY222)) {
            val entry = stored(tlsHop("entry", own))
            val exit = stored(tlsHop("exit"))
            val resolved = CoreConfigContext.ResolvedOutbound(AppConfig.TAG_PROXY, entry, listOf(entry, exit), CoreResolvedType.PROXYCHAIN)
            val config = V2rayConfig(
                log = V2rayConfig.LogBean(),
                inbounds = arrayListOf(),
                outbounds = arrayListOf(),
                routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
            )

            CoreConfigManager::class.java.getDeclaredMethod(
                "handleProxyChainResolvedOutbound", CoreConfigContext.ResolvedOutbound::class.java,
                Boolean::class.javaPrimitiveType, MutableSet::class.java, V2rayConfig::class.java,
            ).apply { isAccessible = true }.invoke(CoreConfigManager, resolved, false, mutableSetOf<String>(), config)

            val (first, last) = config.outbounds
            assertEquals(last.tag, first.streamSettings!!.sockopt!!.dialerProxy)
            assertEquals(own, first.streamSettings!!.sockopt!!.dialMode)
            assertNull(last.streamSettings!!.sockopt?.dialerProxy)
            assertEquals(DEFAULT_DECOY222, last.streamSettings!!.sockopt?.dialMode)
        }
    }

    @Test
    fun aLatencyTestConfigCarriesNoGlobalDecoy222DialModeWhileTheSessionOneDoes() = withDecoy222Settings {
        fun tlsProfile(mode: String?) = ProfileItem.create(EConfigType.VLESS).apply {
            network = "tcp"
            server = "192.0.2.1"
            serverPort = "443"
            security = AppConfig.TLS
            sni = "example.com"
            dialMode = mode
        }
        fun configOf(vararg outbounds: V2rayConfig.OutboundBean) = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(*outbounds),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )
        // The session keeps what convert built.
        val session = configOf(checkNotNull(CoreOutboundBuilder.convert(tlsProfile(null))))
        assertEquals(DEFAULT_DECOY222, session.outbounds.single().streamSettings!!.sockopt?.dialMode)

        // A profile's own dialMode stays in a test, even one equal to the global dialMode.
        val test = configOf(
            checkNotNull(CoreOutboundBuilder.convert(tlsProfile(null))),
            checkNotNull(CoreOutboundBuilder.convert(tlsProfile(DEFAULT_DECOY222))),
            // The switch replaced this profile's oob in the session; the test measures it with its own oob.
            checkNotNull(CoreOutboundBuilder.convert(tlsProfile("oob.0"))),
        )
        CoreConfigManager::class.java.getDeclaredMethod("postProcessForSpeedtest", V2rayConfig::class.java)
            .apply { isAccessible = true }.invoke(CoreConfigManager, test)

        assertNull(test.outbounds[0].streamSettings!!.sockopt?.dialMode)
        assertEquals(DEFAULT_DECOY222, test.outbounds[1].streamSettings!!.sockopt?.dialMode)
        assertEquals("oob.0", test.outbounds[2].streamSettings!!.sockopt?.dialMode)
    }

    @Test
    fun anAetherLatencyTestExitKeepsOnlyAProfileOwnedDecoy222DialMode() = withDecoy222Settings {
        fun dialModeInExit(own: String?, forLatencyTest: Boolean = true): String? {
            val profile = ProfileItem.create(EConfigType.VLESS).apply {
                server = "192.0.2.1"
                serverPort = "443"
                security = AppConfig.TLS
                sni = "example.com"
                dialMode = own
            }
            val content = AetherCoreManager.exitConfiguration(
                AetherExit(node = "exit"), configuration = null, logLevel = "warning", forLatencyTest = forLatencyTest,
            ) {
                CoreOutboundBuilder.nodeOf(profile, CoreOutboundBuilder::convert)
            }
            val outbounds = JsonUtil.parseString(content)!!.getAsJsonArray("outbounds")
            return outbounds.single().asJsonObject.getAsJsonObject("streamSettings").getAsJsonObject("sockopt")?.get("dialMode")?.asString
        }

        assertNull(dialModeInExit(null))
        assertEquals(DEFAULT_DECOY222, dialModeInExit(DEFAULT_DECOY222))
        assertEquals(DEFAULT_DECOY222, dialModeInExit(null, forLatencyTest = false))
    }

    @Test
    fun aCoreThatDialsOutThroughAChainHopNeedsThatHop() {
        val warp = ProfileItem.create(EConfigType.AETHER).apply { remarks = "warp"; aetherProtocol = "wg" }
        val hop = ProfileItem.create(EConfigType.VLESS).apply { remarks = "hop"; server = "1.2.3.4"; serverPort = "443" }
        val chained = AetherCore.of(warp).copy(exit = AetherExit.through(listOf(hop)))
        val exitNode = V2rayConfig.OutboundBean(tag = AppConfig.TAG_EXIT_NODE, protocol = "vless")
        val toCore = socks(AppConfig.LOOPBACK, 10819).apply { tag = AppConfig.TAG_PROXY }

        assertTrue(CoreConfigManager.lacksChainHop(chained, listOf(toCore)))
        assertFalse(CoreConfigManager.lacksChainHop(chained, listOf(toCore, exitNode)))
        // A core that dials out plainly gets its own exit-node.
        assertFalse(CoreConfigManager.lacksChainHop(AetherCore.of(warp), listOf(toCore)))
    }

    @Test
    fun whatTheAetherCoreSendsOutLeavesThroughXray() {
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(V2rayConfig.InboundBean(tag = "socks", port = 10808, protocol = "socks")),
            outbounds = arrayListOf(socks(AppConfig.LOOPBACK, 10819), V2rayConfig.OutboundBean(tag = "direct", protocol = "freedom")),
            routing = V2rayConfig.RoutingBean(
                domainStrategy = "AsIs",
                rules = arrayListOf(V2rayConfig.RoutingBean.RulesBean(domain = listOf("geosite:private"), outboundTag = "direct")),
            ),
        )
        val core = CoreConfigManager.routeAetherThroughXray(config, AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --protocol masque")!!, 10822)!!

        val inbound = config.inbounds.last()
        assertEquals(AppConfig.TAG_SECONDARY_SOCKS, inbound.tag)
        assertEquals(10822, inbound.port)
        assertEquals("mixed", inbound.protocol)
        assertEquals(AppConfig.LOOPBACK, inbound.listen)
        assertEquals(true, inbound.settings?.udp)
        assertNull(inbound.sniffing)

        val outbound = config.outbounds.last()
        assertEquals(AppConfig.TAG_EXIT_NODE, outbound.tag)
        assertEquals("freedom", outbound.protocol)
        assertNull(outbound.mux)

        // What comes in on that inbound goes out by that outbound, before any other rule is asked.
        assertEquals(2, config.routing.rules.size)
        assertEquals(listOf(AppConfig.TAG_SECONDARY_SOCKS), config.routing.rules.first().inboundTag)
        assertEquals(AppConfig.TAG_EXIT_NODE, config.routing.rules.first().outboundTag)

        assertEquals("socks5://127.0.0.1:10822", core.arguments.last())
    }

    @Test
    fun aConfigurationThatListensOnTheSecondarySocksPortItselfIsLeftAsItIs() {
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(V2rayConfig.InboundBean(tag = "socks", port = 10822, protocol = "socks")),
            outbounds = arrayListOf(socks(AppConfig.LOOPBACK, 10819)),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )

        assertNull(CoreConfigManager.routeAetherThroughXray(config, AetherCore.ofCommand("aether --bind 127.0.0.1:10819")!!, 10822))
        assertEquals(1, config.inbounds.size)
        assertEquals(1, config.outbounds.size)
        assertTrue(config.routing.rules.isEmpty())
    }

    @Test
    fun theExitNodeCarriesTheFinalMaskAndDialModeOfTheAetherProfile() {
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(socks(AppConfig.LOOPBACK, 10819)),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )
        val mask = """{"tcp": [{"type": "fragment"}]}"""
        val core = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --protocol masque")!!.copy(exit = AetherExit(mask, "code-1"))

        val routed = CoreConfigManager.routeAetherThroughXray(config, core, 10822)!!

        val exitNode = config.outbounds.last()
        assertEquals(AppConfig.TAG_EXIT_NODE, exitNode.tag)
        assertEquals("freedom", exitNode.protocol)
        assertEquals(JsonUtil.parseString(mask), exitNode.streamSettings?.finalmask)
        assertEquals("code-1", exitNode.streamSettings?.sockopt?.dialMode)
        // The outbound to the core stays as it was: what it reaches is on the loopback address.
        assertNull(config.outbounds.first().streamSettings?.sockopt?.dialMode)
        assertEquals(core.exit, routed.exit)
    }

    @Test
    fun aProfileChosenAsTheExitNodeIsTheExitNodeChangedInItsTagAlone() {
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(socks(AppConfig.LOOPBACK, 10819)),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )
        val node = V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "trojan")
        val core = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --protocol masque")!!.copy(exit = AetherExit(node = "germany"))

        val routed = CoreConfigManager.routeAetherThroughXray(config, core, 10822) {
            if (it == "germany") ExitNodeOutbound.Built(node) else ExitNodeOutbound.NotFound
        }!!

        val exitNode = config.outbounds.last()
        assertEquals(AppConfig.TAG_EXIT_NODE, exitNode.tag)
        assertEquals("trojan", exitNode.protocol)
        assertEquals(AppConfig.TAG_EXIT_NODE, config.routing.rules.first().outboundTag)
        assertEquals(core.exit, routed.exit)
        assertEquals("socks5://127.0.0.1:10822", routed.arguments.last())
    }

    @Test
    fun aCoreWhoseExitNodeNameGivesNoOutboundDoesNotStartWithoutIt() {
        val gone = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --protocol masque")!!.copy(exit = AetherExit(node = "gone"))
        val toCore = socks(AppConfig.LOOPBACK, 10819).apply { tag = AppConfig.TAG_PROXY }
        val vless = V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "vless")
        // Renamed or deleted, the name of several, or the one that gives no outbound: each is told as itself.
        for (problem in listOf(ExitNodeOutbound.NotFound, ExitNodeOutbound.SameName, ExitNodeOutbound.NoOutbound)) {
            assertEquals(problem, CoreConfigManager.exitNodeProblem(gone, listOf(toCore)) { problem })
        }
        assertNull(CoreConfigManager.exitNodeProblem(gone, listOf(toCore)) { ExitNodeOutbound.Built(vless) })
        // A chain's hop that is the exit-node already, or freedom, needs no node.
        val hop = V2rayConfig.OutboundBean(tag = AppConfig.TAG_EXIT_NODE, protocol = "vless")
        assertNull(CoreConfigManager.exitNodeProblem(gone, listOf(toCore, hop)) { ExitNodeOutbound.NotFound })
        assertNull(CoreConfigManager.exitNodeProblem(gone.copy(exit = AetherExit.PLAIN), listOf(toCore)) { error("no node to look up") })
        // A core with an upstream of its own dials out through no exit-node at all.
        val own = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --upstream socks5://127.0.0.1:1080")!!.copy(exit = AetherExit(node = "gone"))
        assertNull(CoreConfigManager.exitNodeProblem(own, listOf(toCore)) { ExitNodeOutbound.NotFound })

        // And the configuration is left as it was.
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(toCore),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )
        assertNull(CoreConfigManager.routeAetherThroughXray(config, gone, 10822) { ExitNodeOutbound.NotFound })
        assertTrue(config.inbounds.isEmpty())
        assertEquals(listOf(toCore), config.outbounds)
        assertTrue(config.routing.rules.isEmpty())
    }

    @Test
    fun theExitNodeIsLookedUpOnceForTheCheckAndTheOutboundAlike() {
        // What a lookup finds can change between two, as when an update renames the profile; the first answer counts.
        val answers = ArrayDeque(listOf<ExitNodeOutbound>(ExitNodeOutbound.Built(V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "trojan")), ExitNodeOutbound.NotFound))
        var lookups = 0
        val node = CoreConfigManager.lookedUpOnce { lookups++; answers.removeFirst() }
        val core = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --protocol masque")!!.copy(exit = AetherExit(node = "germany"))
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(socks(AppConfig.LOOPBACK, 10819)),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )

        assertNull(CoreConfigManager.exitNodeProblem(core, config.outbounds, node))
        // Else the port of the secondary inbound would be blamed for the profile that went missing in between.
        assertEquals("socks5://127.0.0.1:10822", CoreConfigManager.routeAetherThroughXray(config, core, 10822, node)!!.arguments.last())
        assertEquals("trojan", config.outbounds.last().protocol)
        assertEquals(1, lookups)
    }

    @Test
    fun theSessionsCoreCarriesTheContentOfItsExitNodeInItsKey() {
        val core = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --protocol masque")!!.copy(exit = AetherExit(node = "germany"))
        val built = ExitNodeOutbound.Built(V2rayConfig.OutboundBean(tag = AppConfig.TAG_PROXY, protocol = "trojan"), content = "c0ffee")

        assertEquals(AetherExit(node = "germany", nodeContent = "c0ffee"), CoreConfigManager.withNodeContent(core, { built }).exit)
        // Without a node, or a node that gave no outbound, the core is as it was.
        assertEquals(core, CoreConfigManager.withNodeContent(core) { ExitNodeOutbound.NotFound })
        val plain = core.copy(exit = AetherExit.PLAIN)
        assertEquals(plain, CoreConfigManager.withNodeContent(plain) { error("no node to look up") })
    }

    @Test
    fun aCoreWithAnUpstreamOfItsOwnLeavesTheConfigurationAlone() {
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(socks(AppConfig.LOOPBACK, 10819)),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )
        val own = AetherCore.ofCommand("aether --bind 127.0.0.1:10819 --upstream socks5://127.0.0.1:1080")!!

        assertEquals(own, CoreConfigManager.routeAetherThroughXray(config, own, 10822))
        assertTrue(config.inbounds.isEmpty())
        assertEquals(1, config.outbounds.size)
        assertTrue(config.routing.rules.isEmpty())
    }

    @Test
    fun aLatencyTestsOutboundsCarryNoMuxAndPassEveryNameOn() {
        // A test has no DNS: a name looked up by Xray would be asked of the phone's own resolver, outside the tunnel.
        val outbounds = listOf(
            socks("127.0.0.1", 10819).apply { targetStrategy = AppConfig.TARGET_STRATEGY_FORCE_IPV4V6 },
            socks("203.0.113.7", 1080).apply { targetStrategy = "UseIPv4" },
            socks("203.0.113.8", 1080),
        )
        assertTrue(outbounds.all { it.mux != null })

        CoreConfigManager.trimOutboundsForSpeedtest(outbounds)

        assertTrue(outbounds.all { it.mux == null && it.targetStrategy == null })
    }

    @Test
    fun aLatencyTestRefusesWhatTheSessionRefusesForTheCoresOfItsGroupsFallback() {
        val member = ProfileItem.create(EConfigType.AETHER).apply { remarks = "member warp"; aetherProtocol = "wg" }
        val other = ProfileItem.create(EConfigType.AETHER).apply { remarks = "chain warp"; aetherProtocol = "masque" }
        val entry = ProfileItem.create(EConfigType.VLESS).apply { remarks = "entry"; server = "203.0.113.7"; serverPort = "443" }
        val group = CoreConfigContext.ResolvedOutbound(AppConfig.TAG_PROXY, stored(member), listOf(stored(member)), CoreResolvedType.POLICYGROUP)
        // The fallback, a chain whose Aether hop dials out through entry: another core.
        val fallback = CoreConfigContext.ResolvedOutbound("fallback", stored(other), listOf(stored(other), stored(entry)), CoreResolvedType.PROXYCHAIN)

        assertEquals(AetherDependency.Conflicting, CoreConfigManager.speedtestCoresRefusal(listOf(group, fallback)))
        // The primary alone, or a fallback without a core of its own, or on the same core, is measured.
        assertNull(CoreConfigManager.speedtestCoresRefusal(listOf(group)))
        val plain = CoreConfigContext.ResolvedOutbound("fallback", stored(entry), listOf(stored(entry)), CoreResolvedType.NORMAL)
        assertNull(CoreConfigManager.speedtestCoresRefusal(listOf(group, plain)))
        val same = CoreConfigContext.ResolvedOutbound("fallback", stored(member), listOf(stored(member)), CoreResolvedType.NORMAL)
        assertNull(CoreConfigManager.speedtestCoresRefusal(listOf(group, same)))
    }

    @Test
    fun aLeastPingOrLeastLoadGroupFallsBackToItsOwnFirstMember() {
        val group = ProfileItem.create(EConfigType.POLICYGROUP).apply { policyGroupFallbackTag = "other" }
        val first = "proxy-group-1-a"
        // Their own first member, whatever fallback the group names, so that a probe missing or failing does not send a
        // matched rule through the main profile.
        assertEquals(first, CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.LEAST_PING, group, first))
        assertEquals(first, CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.LEAST_LOAD, group, first))
        // Random and round robin that test their members: the fallback the group names, or else their first member.
        assertEquals("other", CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.RANDOM, group, first))
        assertEquals(first, CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.ROUND_ROBIN, group.copy(policyGroupFallbackTag = ""), first))
        assertEquals(first, CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.RANDOM, group.copy(policyGroupFallbackTag = AppConfig.TAG_PROXY), first))
        // The name as the outbound built for the fallback is tagged with: trimmed, and a blank one names none.
        assertEquals("other", CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.RANDOM, group.copy(policyGroupFallbackTag = " other "), first))
        assertEquals(first, CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.ROUND_ROBIN, group.copy(policyGroupFallbackTag = "  "), first))
        // Random or round robin that do not test their members: none.
        assertNull(CoreConfigManager.resolvePolicyGroupFallbackTag(BalancerStrategyType.RANDOM, group.copy(policyGroupTestOutbounds = false), first))
    }

    @Test
    fun onlyLeastPingAndCheckedRandomOrRoundRobinGroupsGetTheStandardObservatory() {
        assertTrue(CoreConfigManager.shouldUseStandardObservatory(BalancerStrategyType.LEAST_PING, "proxy-group-1-a"))
        assertTrue(CoreConfigManager.shouldUseStandardObservatory(BalancerStrategyType.LEAST_PING, null))
        // Least load keeps its burst observatory alone, its fallback set now.
        assertFalse(CoreConfigManager.shouldUseStandardObservatory(BalancerStrategyType.LEAST_LOAD, "proxy-group-1-a"))
        assertTrue(CoreConfigManager.shouldUseStandardObservatory(BalancerStrategyType.RANDOM, "proxy-group-1-a"))
        assertFalse(CoreConfigManager.shouldUseStandardObservatory(BalancerStrategyType.ROUND_ROBIN, null))
    }

    @Test
    fun aChinaModeDomainTriesTheDomesticServersForAChineseIpThenTheRemoteOne() {
        val configContext = CoreConfigContext(
            context = mock<Context>(),
            guid = "guid",
            // The region of the China preset, whose last two rules are geoip:cn and geosite:cn, see
            // CoreConfigContextBuilder.calculateRoutingRegionForDns.
            routingRegion = "cn",
            routingDomainRules = listOf(
                CoreConfigContext.RoutingDomainRule(listOf("geosite:google"), AppConfig.TAG_PROXY),
                CoreConfigContext.RoutingDomainRule(listOf(AppConfig.GEOSITE_CN), AppConfig.TAG_DIRECT),
            ),
        )
        val remoteDns = listOf("https://8.8.8.8/dns-query")
        val domesticDns = listOf("223.5.5.5", "119.29.29.29")
        // In the order configureDns adds them, with Validate Region turned on.
        val servers = ArrayList<Any>()
        CoreConfigManager.buildDnsFromRoutingRules(configContext, servers, remoteDns, domesticDns, excludeRegionDomains = true)
        CoreConfigManager.buildDnsValidateRegionFromRoutingRules(configContext, servers, remoteDns, domesticDns, validateRegion = true)

        // The servers the core asks for a geosite:cn domain: those whose domains match, in order, none of them with
        // finalQuery.
        val asked = servers.filterIsInstance<V2rayConfig.DnsBean.ServersBean>()
            .filter { AppConfig.GEOSITE_CN in it.domains.orEmpty() }
        assertEquals(listOf(null, null, null), asked.map { it.finalQuery })
        // A Chinese IP from each domestic server first, then any answer from the remote server. Since upstream PR 6532
        // the domestic servers no longer give any answer after that.
        assertEquals(domesticDns + remoteDns, asked.map { it.address })
        assertEquals(listOf(listOf(AppConfig.GEOIP_CN), listOf(AppConfig.GEOIP_CN), null), asked.map { it.expectIPs })
        // The domestic servers query as domestic-dns, which goes direct; the remote one as the DNS module, through the
        // proxy.
        val domestic = AppConfig.TAG_DOMESTIC_DNS
        assertEquals(listOf(domestic, domestic, null), asked.map { it.tag })

        // With Validate Region off, as it is by default, the domestic servers answer it as any other direct domain, the last
        // one finally.
        val plain = ArrayList<Any>()
        CoreConfigManager.buildDnsFromRoutingRules(configContext, plain, remoteDns, domesticDns, excludeRegionDomains = false)
        CoreConfigManager.buildDnsValidateRegionFromRoutingRules(configContext, plain, remoteDns, domesticDns, validateRegion = false)
        val askedPlain = plain.filterIsInstance<V2rayConfig.DnsBean.ServersBean>()
            .filter { AppConfig.GEOSITE_CN in it.domains.orEmpty() }
        assertEquals(domesticDns, askedPlain.map { it.address })
        assertEquals(listOf(null, null), askedPlain.map { it.expectIPs })
        assertEquals(listOf(null, true), askedPlain.map { it.finalQuery })
    }

    @Test
    fun fakeDnsListsExactlyTheDomainsTheOtherDnsServersList() {
        fun context(vararg rules: CoreConfigContext.RoutingDomainRule, region: String? = null) =
            CoreConfigContext(context = mock<Context>(), guid = "guid", routingRegion = region, routingDomainRules = rules.toList())
        // The domain rules of the Iran preset, where geosite:cn has no rule, and of the China preset, where it has one.
        val iran = context(
            CoreConfigContext.RoutingDomainRule(listOf("geosite:category-ads-all"), AppConfig.TAG_BLOCKED),
            CoreConfigContext.RoutingDomainRule(listOf("geosite:private"), AppConfig.TAG_DIRECT),
            CoreConfigContext.RoutingDomainRule(listOf("domain:ir", "geosite:category-ir"), AppConfig.TAG_DIRECT),
        )
        // The China preset also has the region cn, whose servers configureDns adds when Validate Region is on.
        val china = context(
            CoreConfigContext.RoutingDomainRule(listOf("geosite:google"), AppConfig.TAG_PROXY),
            CoreConfigContext.RoutingDomainRule(listOf("geosite:private"), AppConfig.TAG_DIRECT),
            CoreConfigContext.RoutingDomainRule(listOf(AppConfig.GEOSITE_CN), AppConfig.TAG_DIRECT),
            region = "cn",
        )
        for (configContext in listOf(iran, china)) {
            val v2rayConfig = V2rayConfig(
                log = V2rayConfig.LogBean(),
                inbounds = arrayListOf(),
                outbounds = arrayListOf(),
                routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
            )
            // Every DNS server, however configureDns adds it, with the DNS settings of an empty store.
            CoreConfigManager.configureDns(configContext, v2rayConfig, emptyMap())
            val listed = v2rayConfig.dns?.servers.orEmpty().filterIsInstance<V2rayConfig.DnsBean.ServersBean>()
                .flatMap { it.domains.orEmpty() }.toSet()
            val fakeDns = CoreConfigManager.fakeDnsDomains(configContext).toSet()
            // With disableFallbackIfMatch the core asks only the servers whose domains match, and it skips fakedns when it
            // looks a name up itself: a domain that fakedns alone lists would find no server.
            assertEquals(emptySet<String>(), fakeDns - listed, "fakedns lists these, and no other DNS server does")
            // fakedns, the first server, answers an app first only for the domains it lists: a domain that another server
            // lists and fakedns does not would give the app a real address.
            assertEquals(emptySet<String>(), listed - fakeDns, "a DNS server lists these, and fakedns does not")

            // With Validate Region turned on, the servers configureDns adds then, in its order: the region's as well.
            val withRegion = ArrayList<Any>()
            val remoteDns = listOf(AppConfig.DNS_PROXY)
            val domesticDns = listOf(AppConfig.DNS_DIRECT)
            CoreConfigManager.buildDnsFromRoutingRules(configContext, withRegion, remoteDns, domesticDns, excludeRegionDomains = true)
            CoreConfigManager.buildDnsValidateRegionFromRoutingRules(configContext, withRegion, remoteDns, domesticDns, validateRegion = true)
            val listedWithRegion = withRegion.filterIsInstance<V2rayConfig.DnsBean.ServersBean>()
                .flatMap { it.domains.orEmpty() }.toSet()
            assertEquals(fakeDns, listedWithRegion, "with Validate Region on, the DNS servers list other domains than fakedns")
        }
        // A blocked domain, which the routing alone blocks, and geosite:cn without a rule are left to the remote servers.
        assertEquals(listOf("geosite:private", "domain:ir", "geosite:category-ir"), CoreConfigManager.fakeDnsDomains(iran))
        assertEquals(listOf("geosite:google", "geosite:private", AppConfig.GEOSITE_CN), CoreConfigManager.fakeDnsDomains(china))
    }

    @Test
    fun aDomainTheRoutingBlocksGetsNoHost() {
        // PattNG: as in PattN, the routing alone blocks a domain; upstream gave it the host 127.0.0.1 as well.
        val configContext = CoreConfigContext(
            context = mock<Context>(),
            guid = "guid",
            routingRegion = null,
            routingDomainRules = listOf(
                CoreConfigContext.RoutingDomainRule(listOf("geosite:category-ads-all", "domain:ads.example"), AppConfig.TAG_BLOCKED),
                CoreConfigContext.RoutingDomainRule(listOf("geosite:private"), AppConfig.TAG_DIRECT),
            ),
        )
        val v2rayConfig = V2rayConfig(
            log = V2rayConfig.LogBean(),
            inbounds = arrayListOf(),
            outbounds = arrayListOf(),
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = arrayListOf()),
        )

        CoreConfigManager.configureDns(configContext, v2rayConfig, emptyMap())

        val hosts = v2rayConfig.dns?.hosts.orEmpty()
        for (blocked in listOf("geosite:category-ads-all", "domain:ads.example")) {
            assertFalse(blocked in hosts, "$blocked has a host: $hosts")
        }
        // The hosts every configuration gets stay.
        assertEquals(AppConfig.GOOGLEAPIS_COM_DOMAIN, hosts[AppConfig.GOOGLEAPIS_CN_DOMAIN])
        // No DNS server lists a blocked domain either: those that take every other domain answer it.
        val listed = v2rayConfig.dns?.servers.orEmpty().filterIsInstance<V2rayConfig.DnsBean.ServersBean>()
            .flatMap { it.domains.orEmpty() }
        assertFalse("geosite:category-ads-all" in listed, "listed: $listed")
        assertTrue("geosite:private" in listed, "listed: $listed")
    }

    companion object {
        /**
         * The settings storage as a subclass-mocked handle, as CoreOutboundBuilderTest makes one: MMKV's decode methods
         * are native, which the default inline mock maker cannot stand in for, and MMKV.initialize never runs in unit
         * tests. configureDns reads its DNS settings as strings, which this handle, and those of the other tests that
         * bind the storage first, answer with null, so that their defaults apply; and three switches, all off by default,
         * which this handle answers with their defaults, as do those of the other tests.
         */
        private val settings: MMKV = Mockito.mock(MMKV::class.java, Mockito.withSettings().mockMaker(MockMakers.SUBCLASS))

        @BeforeAll
        @JvmStatic
        fun initializeSettingsStorage() {
            // The storages of MmkvManager are lazy: the static mock must stand when the settings one is first read.
            mockStatic(MMKV::class.java).use {
                it.`when`<MMKV> { MMKV.mmkvWithID("SETTING", MMKV.MULTI_PROCESS_MODE) }.thenReturn(settings)
                MmkvManager.decodeSettingsBool("test-initialize", false)
            }
            whenever(settings.decodeBool(any(), any())).thenAnswer { it.getArgument<Boolean>(1) }
            whenever(settings.decodeString(any(), any<String>())).thenAnswer { it.getArgument<String?>(1) }
        }
    }
}

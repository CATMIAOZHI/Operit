package com.ai.assistance.operit.core.agent.collaboration

import org.junit.Assert.*
import org.junit.Test

class AgentMailboxTest {
    @Test fun multilinePayloadDoesNotIndentProtocolHeaders() {
        val message = AgentMessage("message-id", "/root", "/root/worker", AgentMessageKind.MESSAGE, "one\ntwo")
        assertTrue(message.render().startsWith("Message ID: message-id\nMessage Type: MESSAGE\n"))
        assertTrue(message.render().endsWith("Payload:\none\ntwo"))
    }

    @Test fun aSenderIdIsWrittenBetweenTheSenderAndThePayload() {
        val message = AgentMessage("id", "/root/worker", "/root", AgentMessageKind.MESSAGE, "hi", senderId = "child-7")
        assertTrue(message.render().contains("Sender: /root/worker\nSender ID: child-7\nPayload:"))
        assertTrue(message.render().contains("Payload:\nhi\n\n[Midway message: subagent /root/worker was still running when it sent this."))
    }

    @Test fun onlyAMessageGoingUpSaysItsSenderIsStillRunning() {
        fun ended(sender: String, recipient: String, kind: AgentMessageKind) =
            AgentMessage("id", sender, recipient, kind, "text").render(orbit = true).endsWith("]")
        assertTrue(ended("/root/worker", "/root", AgentMessageKind.MESSAGE))
        assertTrue(ended("/root/worker/child", "/root/worker", AgentMessageKind.MESSAGE))
        // The end of a grandchild goes to its own parent, and the note says so.
        assertTrue(AgentMessage("id", "/root/a/b", "/root", AgentMessageKind.MESSAGE, "text").render().endsWith("reaches /root/a.]"))
        assertFalse(ended("/root/worker", "/root", AgentMessageKind.FINAL_ANSWER))
        assertFalse(ended("/root/worker", "/root", AgentMessageKind.STATUS))
        assertFalse(ended("/root", "/root/worker", AgentMessageKind.MESSAGE))
        assertFalse(ended("/root/a", "/root/b", AgentMessageKind.MESSAGE))
    }

    @Test fun onlyOrbitEnvelopeSaysWhenItWasSentAndWhoIsWho() {
        val toChild = AgentMessage("id", "/root", "/root/worker", AgentMessageKind.NEW_TASK, "go", sentAt = 0L)
        val text = toChild.render(orbit = true)
        assertTrue(Regex("\nSent at: \\[1970-01-0\\d \\w{3} \\d{2}:\\d{2}:\\d{2} UTC[^\\n]+]\n").containsMatchIn(text))
        assertTrue(text.contains("Roles: sender /root is the main agent, your parent; you (/root/worker) are a subagent\nPayload:\ngo"))
        val report = AgentMessage("id", "/root/worker", "/root", AgentMessageKind.FINAL_ANSWER, "done")
        assertTrue(report.render(orbit = true).contains("Roles: sender /root/worker is your subagent; you (/root) are the main agent\n"))
        val peer = AgentMessage("id", "/root/a", "/root/b", AgentMessageKind.MESSAGE, "hi")
        assertTrue(peer.render(orbit = true).contains("Roles: sender /root/a is another subagent; you (/root/b) are a subagent\n"))
        listOf(toChild, report, peer).forEach {
            assertFalse(it.render().contains("\nSent at:"))
            assertFalse(it.render().contains("\nRoles:"))
            assertTrue(it.render().endsWith("Payload:\n${it.text}"))
        }
    }

    @Test fun restoredOrdinaryAgentPromptDoesNotPromiseOrbitHeaders() {
        val prompt = """
            before
            You are the subagent /root/worker, not the main agent /root. Each agent message states when
            it was sent (Sent at) and who sent it (Roles); /root is the main agent that talks
            with the user.
            after
        """.trimIndent()
        assertEquals(prompt, collaborationSystemPromptForScope(prompt, true))
        val ordinary = collaborationSystemPromptForScope(prompt, false)
        assertEquals("before\nYou are the subagent /root/worker, not the main agent /root.\nafter", ordinary)
        assertEquals(ordinary, collaborationSystemPromptForScope(ordinary, false))
        val nested = prompt + "\n" + prompt.replace("/root/worker", "/root/worker/child")
        val cleaned = collaborationSystemPromptForScope(nested, false)
        assertFalse(cleaned.contains("Sent at"))
        assertFalse(cleaned.contains("Roles"))
        assertTrue(cleaned.contains("You are the subagent /root/worker/child, not the main agent /root."))
    }

    @Test fun savedAgentPromptLosesTheOldSayingThatMessagesDoNotWake() {
        val saved = """
            use canonical /root/... paths to address other branches. send_message queues input
            without waking idle agents; followup_task starts a new turn when idle.
            it does not reply to a peer who contacted you.
            If an idle non-root recipient must do more work, use followup_task;
            send_message alone will not wake it. Respect explicit independent-review or
        """.trimIndent()
        listOf(true, false).forEach { orbit ->
            val current = collaborationSystemPromptForScope(saved, orbit)
            assertFalse(current.contains("will not wake"))
            assertFalse(current.contains("without waking"))
            assertTrue(current.contains("branches. $SEND_MESSAGE_RULE\n"))
            assertTrue(current.contains("\n$MESSAGE_TURN_RULE Respect explicit"))
            assertEquals(current, collaborationSystemPromptForScope(current, orbit))
        }
    }

    @Test fun orbitCompletionNoticeRetainsEnvelopeContextInBothLanguages() {
        val report = AgentMessage("report-id", "/root/worker", "/root", AgentMessageKind.FINAL_ANSWER,
            "done", senderId = "child-7", sentAt = 0L, sentZone = "UTC")
        listOf(false, true).forEach { english ->
            val notice = com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.text(english, listOf(report))
            assertTrue(notice.contains("Sender ID: child-7\nSent at:"))
            assertTrue(notice.contains("\nRoles: sender /root/worker is your subagent;"))
            assertTrue(notice.contains("\nPayload:\ndone"))
        }
    }

    @Test fun savedAgentPromptLearnsThatMessagesWakeAnOrbitMainAgent() {
        val saved = "use canonical paths.\nsend_message reaches a running agent at its next boundary and wakes an idle subagent " +
            "(never the root); followup_task assigns a new task.\nWhen a finding"
        listOf(true, false).forEach { orbit ->
            val current = collaborationSystemPromptForScope(saved, orbit)
            assertEquals("use canonical paths.\n$SEND_MESSAGE_RULE\nWhen a finding", current)
            assertEquals(current, collaborationSystemPromptForScope(current, orbit))
        }
    }

    @Test fun onlyMarkedRecentMessagesAndReportsStartTheRootsTurn() {
        fun starts(kind: AgentMessageKind, mark: Boolean?, status: CollaborationStatus? = null, sentAt: Long? = 2_000L) =
            AgentMessage("id", "/root/worker", "/root", kind, "text", sentAt = sentAt, wakesRoot = mark)
                .startsRootTurn(1_000L) { status }
        assertTrue(starts(AgentMessageKind.MESSAGE, true))
        assertFalse(starts(AgentMessageKind.MESSAGE, false))
        // Saved before messages could wake the main agent, whatever became of its sender.
        assertFalse(starts(AgentMessageKind.MESSAGE, null, CollaborationStatus.COMPLETED))
        assertFalse(starts(AgentMessageKind.MESSAGE, true, sentAt = 1_000L))
        assertFalse(starts(AgentMessageKind.MESSAGE, true, sentAt = null))
        assertTrue(starts(AgentMessageKind.FINAL_ANSWER, true))
        assertFalse(starts(AgentMessageKind.FINAL_ANSWER, false, CollaborationStatus.COMPLETED))
        assertTrue(starts(AgentMessageKind.STATUS, null, CollaborationStatus.FAILED))
        assertFalse(starts(AgentMessageKind.STATUS, null, CollaborationStatus.INTERRUPTED))
    }

    @Test fun aStopKeepsUnreadMailButTakesItsWakeAway() {
        fun mail(id: String, from: String, kind: AgentMessageKind) =
            AgentMessage(id, "/root/worker", "/root", kind, "text", senderId = from, wakesRoot = true)
        val state = listOf(
            mail("1", "child-a", AgentMessageKind.MESSAGE),
            mail("2", "child-a", AgentMessageKind.FINAL_ANSWER),
            mail("3", "child-c", AgentMessageKind.MESSAGE),
        ).fold(initial) { state, message -> state.enqueue("chat-a", message) }
        fun marks(state: CollaborationState) = state.find("chat-a", "/root")!!.messages.map { it.id to it.wakesRoot }
        // One subagent stopped: only what it said midway.
        val one = state.withoutRootWake("chat-a", from = "child-a")
        assertEquals(listOf("1" to false, "2" to true, "3" to true), marks(one))
        assertSame(one, one.withoutRootWake("chat-a", from = "child-a"))
        // The user stopped the whole tree: everything unread waits for the next turn.
        assertEquals(listOf("1" to false, "2" to false, "3" to false), marks(state.withoutRootWake("chat-a")))
        assertSame(state, state.withoutRootWake("chat-b"))
    }

    @Test fun aMidwayNoticeSaysNothingCameBackAndHowTheSenderStands() {
        val quiet = com.ai.assistance.operit.features.orbit.OrbitReactionNotice.NOTHING_TO_DO
        val midway = AgentMessage("m", "/root/worker", "/root", AgentMessageKind.MESSAGE, "found it", senderId = "child-7", sentAt = 0L)
        fun note(english: Boolean, mail: List<AgentMessage>, vararg now: Pair<String, CollaborationStatus>) =
            com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.text(english, mail, mapOf(*now))
        fun title(note: String) = com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.titleOf(note)

        val zh = note(false, listOf(midway), "child-7" to CollaborationStatus.RUNNING)
        assertEquals("子代理中途消息：worker", title(zh))
        assertTrue(zh.contains("这是中途消息，不是最终结果"))
        assertTrue(zh.contains("- /root/worker：还在运行，没有交回最终结果"))
        assertTrue(zh.contains("没有紧急的事就不要打扰用户"))
        listOf("send_message", "wait_agent", quiet).forEach { assertTrue(zh.contains(it)) }
        assertFalse(zh.contains("做完了"))
        val en = note(true, listOf(midway), "child-7" to CollaborationStatus.RUNNING)
        assertEquals("Midway message from a subagent: worker", title(en))
        assertTrue(en.contains("- /root/worker: still running, no final result yet"))

        // The app closed on it: there is nothing to wait for.
        val stopped = note(false, listOf(midway), "child-7" to CollaborationStatus.INTERRUPTED)
        assertTrue(stopped.contains("- /root/worker：没做完就中断了"))
        assertFalse(stopped.contains("wait_agent"))
        assertTrue(stopped.contains("followup_task"))

        // Together with another agent's result, each is named for what it is.
        val done = AgentMessage("f", "/root/other", "/root", AgentMessageKind.FINAL_ANSWER, "done", senderId = "child-8", sentAt = 0L)
        val both = note(false, listOf(midway, done), "child-7" to CollaborationStatus.RUNNING, "child-8" to CollaborationStatus.COMPLETED)
        assertEquals("子代理回来了：other", title(both))
        assertTrue(both.contains("- /root/worker：还在运行，没有交回最终结果\n- /root/other：交回了最终结果\n"))
        // A plain result needs no such list; one that works again does.
        assertFalse(note(false, listOf(done), "child-8" to CollaborationStatus.COMPLETED).contains("现在的状态"))
        assertTrue(note(false, listOf(done), "child-8" to CollaborationStatus.RUNNING).contains("交回了最终结果，现在又在运行"))
    }

    @Test fun mailOfStoppedWorkOnlyComesAlong() {
        val midway = AgentMessage("m", "/root/b", "/root", AgentMessageKind.MESSAGE, "found it", senderId = "child-b", sentAt = 0L, wakesRoot = true)
        val stopped = AgentMessage("s", "/root/a", "/root", AgentMessageKind.STATUS, "/root/a: INTERRUPTED", senderId = "child-a", sentAt = 0L, wakesRoot = false)
        val before = stopped.copy(id = "b", kind = AgentMessageKind.MESSAGE, text = "looking")
        fun note(vararg mail: AgentMessage) = com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.text(false, mail.toList(),
            mapOf("child-a" to CollaborationStatus.INTERRUPTED, "child-b" to CollaborationStatus.RUNNING))
        fun aStopped(ids: String) = "- /root/a：没做完就停下了（这些是它被停止前的邮件，只供参考：Message ID $ids）\n"
        val notice = note(before, stopped, midway)
        assertEquals("子代理中途消息：b", com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.titleOf(notice))
        assertTrue(notice.contains("${aStopped("b, s")}- /root/b：还在运行，没有交回最终结果\n"))
        assertTrue(notice.contains("Message ID: s\n"))
        assertFalse(notice.contains("做完了。"))
        // The same beside a real result.
        val result = note(stopped, midway.copy(kind = AgentMessageKind.FINAL_ANSWER))
        assertEquals("子代理回来了：b", com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.titleOf(result))
        assertTrue(result.contains(aStopped("s")))
        // Set to work again since: only what it wrote before the stop is marked.
        val again = note(before, midway.copy(id = "n", sender = "/root/a", senderId = "child-a"))
        assertTrue(again.contains("只供参考：Message ID b）"))
    }

    @Test fun aNestedAgentsResultIsNotPromisedToTheMainAgent() {
        fun from(path: String) = AgentMessage("id-$path", path, "/root", AgentMessageKind.MESSAGE, "hi", senderId = path, sentAt = 0L)
        fun note(vararg paths: String) = com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.text(
            false, paths.map(::from), paths.associateWith { CollaborationStatus.RUNNING })
        val nested = note("/root/a/find")
        assertTrue(nested.contains("- /root/a/find：还在运行，最终结果会交给 /root/a"))
        assertFalse(nested.contains("会再叫醒你"))
        assertTrue(note("/root/a").contains("最终结果交回时会再叫醒你"))
        // Two agents of one name are told apart in the title.
        assertEquals("子代理中途消息：a/find, b/find, c",
            com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.titleOf(note("/root/a/find", "/root/b/find", "/root/c")))
    }

    private val initial = CollaborationState(agents = listOf(
        CollaborationAgent("chat-a", "/root", "chat-a"),
        CollaborationAgent("chat-a", "/root/worker", "child-a"),
        CollaborationAgent("chat-b", "/root", "chat-b"),
        CollaborationAgent("chat-b", "/root/worker", "child-b"),
    ))

    @Test fun queueOnlyDeliveryPreservesIdleStateAndIsolatesRoots() {
        val message = AgentMessage("1", "/root", "/root/worker", AgentMessageKind.MESSAGE, "hello")
        val queued = initial.enqueue("chat-a", message)
        assertEquals(listOf(message), queued.find("chat-a", "/root/worker")!!.messages)
        assertEquals(CollaborationStatus.IDLE, queued.find("chat-a", "/root/worker")!!.status)
        assertTrue(queued.find("chat-b", "/root/worker")!!.messages.isEmpty())
    }

    @Test fun acknowledgementDoesNotConsumeLaterMessages() {
        val first = AgentMessage("1", "/root", "/root/worker", AgentMessageKind.MESSAGE, "first")
        val second = first.copy(id = "2", text = "second")
        val queued = initial.enqueue("chat-a", first).enqueue("chat-a", second)
        val acknowledged = queued.acknowledge("chat-a", "/root/worker", setOf("1"))
        assertEquals(listOf(second), acknowledged.find("chat-a", "/root/worker")!!.messages)
    }

    @Test fun followupCannotWakeRootButOrdinaryMessageCanTargetIt() {
        val message = AgentMessage("1", "/root/worker", "/root", AgentMessageKind.NEW_TASK, "work")
        assertThrows(IllegalArgumentException::class.java) { initial.enqueue("chat-a", message) }
        val queued = initial.enqueue("chat-a", message.copy(kind = AgentMessageKind.MESSAGE))
        assertEquals(1, queued.find("chat-a", "/root")!!.messages.size)
    }
}

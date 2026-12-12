package com.xnotes.iosapp

import com.xnotes.ai.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import kotlin.test.*

internal class TestAiSecrets : AiKeyStore {
    private val values = mutableMapOf<String, String>()
    override fun get(providerId: String) = values[providerId]
    override fun set(providerId: String, apiKey: String) { values[providerId] = apiKey }
    override fun delete(providerId: String) { values.remove(providerId) }
}

class AiSessionTest {
    private val fs = KFiles.system
    private val dir = KFiles.tempDirectory() / "chat-${Uuids.random()}"
    private val keys = TestAiSecrets()
    private val searchKeys = TestAiSecrets()
    private val provider = AiProviderConfig("a", "A", AiApiProtocol.OPENAI_CHAT,
        "https://a.example/v1", listOf("first", "second"), "first")
    private val other = provider.copy(id = "b", name = "B", baseUrl = "https://b.example/v1")
    private class Request(val provider: String, val model: String, val emit: (AiStreamEvent) -> Unit) : AiCallHandle {
        var cancelled = false
        override fun cancel() { cancelled = true }
        fun answer(text: String) {
            emit(AiStreamEvent.TextDelta(text))
            emit(AiStreamEvent.Done(null))
        }
    }

    private val sent = mutableListOf<AiAsk>()
    private val calls = mutableListOf<Request>()
    private var days = 7
    private fun controller() = AiController(
        IosAiStore(fs, dir, keys, searchKeys = searchKeys),
        chat = AiStream { request, emit -> sent += request; Request(request.provider.id, request.model, emit).also { calls += it } },
        worker = kotlinx.coroutines.Dispatchers.Unconfined,
        trashDays = { days },
        dispatchMain = { it() },
    ).Chat()
    private lateinit var ai: AiController.Chat

    @BeforeTest fun setup() {
        ai = controller()
        ai.account.saveProvider(provider, "key-A")
        ai.account.saveProvider(other, "key-B")
    }

    @AfterTest fun cleanup() { fs.deleteRecursively(dir) }

    @Test fun changingServerNeverReusesAStoredKey() {
        val edited = provider.copy(baseUrl = "https://api.deepseek.com/v1")
        assertEquals("", ai.account.keyForRequest(edited, ""))
        assertEquals("", ai.account.keyForRequest(edited, "key-A"))
        assertEquals("new", ai.account.keyForRequest(edited, "new"))
        assertFalse(sameAiServer(provider.baseUrl, "https://a.example:444/v1"))
        assertTrue(sameAiServer(provider.baseUrl, "https://A.example:443/v1/"))
        val revealed = ai.account.exportConfigJson(includeKeys = true)
        assertTrue(ai.account.applyConfigJson(revealed.replace(provider.baseUrl, edited.baseUrl)).isFailure)
        ai.account.saveProvider(edited, "key-A")
        assertNull(keys.get(provider.id))
    }

    @Test fun deletedProviderBlocksFollowUpUntilExplicitChoiceAcrossRestart() {
        assertTrue(ai.send("private"))
        calls.single().answer("A")
        ai.account.deleteProvider("a")
        ai = controller()
        assertNull(ai.chatProvider)
        assertFalse(ai.send("continue"))
        assertEquals(1, calls.size)
        ai.chooseModel("b", "second")
        assertTrue(ai.send("continue"))
        assertEquals("b", calls.last().provider)
        assertEquals("second", calls.last().model)
        assertEquals("first", ai.account.settings.resolvedModel())
    }

    @Test fun oldOrRetargetedHistoryNeedsExplicitSelection() {
        ai.account.store.saveSessions(listOf(AiChatSession("old", "old", 1, 1, listOf(AiTurn("q", "user", "private")))))
        ai = controller()
        assertFalse(ai.send("follow up"))
        ai.chooseModel("a", "first")
        ai.account.saveProvider(provider.copy(baseUrl = "https://new.example/v1"), "new")
        assertFalse(ai.send("continue"))
        assertTrue(calls.isEmpty())
    }

    @Test fun switchingSessionsKeepsIndependentAnswersAndDrafts() {
        ai.chooseModel("a", "second")
        assertTrue(ai.send("one"))
        val one = ai.activeSessionId
        ai.draft = "next"
        ai.attach(one, AiAttachment(base64Data = "png"))
        val two = ai.newSession().id
        assertTrue(ai.draft.isEmpty() && ai.attachments.isEmpty())
        assertFalse(calls.first().cancelled)
        ai.chooseModel("b", "first")
        assertTrue(ai.send("two"))
        calls.first().answer("answer one")
        assertTrue(ai.streaming)
        ai.selectSession(one)
        assertEquals("answer one", ai.activeSession.turns.last().text)
        assertEquals("next", ai.draft)
        assertEquals("png", ai.attachments.single().base64Data)
        calls.last().answer("answer two")
        ai = controller()
        ai.selectSession(two)
        assertEquals("answer two", ai.activeSession.turns.last().text)
        ai.selectSession(one)
        assertEquals("second", ai.chatModel)
    }

    @Test fun lateCompletionCannotEndNewRequestOrReviveDeletedChat() {
        ai.send("one")
        ai.stop()
        assertTrue(calls.first().cancelled)
        ai.send("two")
        calls.first().answer("obsolete")
        assertTrue(ai.streaming)
        assertEquals("", ai.liveText)
        val id = ai.activeSessionId
        ai.account.deleteSession(id)
        assertTrue(calls.last().cancelled)
        calls.last().answer("late answer")
        ai = controller()
        assertTrue(ai.account.sessions.isEmpty())
        assertEquals(id, ai.account.trash.single().id)
        ai.restoreSession(id)
        assertTrue(ai.activeSession.turns.none { it.text == "late answer" || it.text == "obsolete" })
        assertFalse(ai.streaming)
        ai.account.deleteSession(id)
        ai.account.deleteSession(id) // A second confirmation from another window must not purge the chat.
        val trashed = ai.account.trash.single()
        ai.account.deleteSession(id, trashed.trashedAt)
        assertTrue(controller().account.store.loadSessions().isEmpty())
    }

    @Test fun trashUsesNoteRetentionAndDisabledTrashDeletesImmediately() {
        ai.send("one")
        calls.single().answer("answer")
        val chat = ai.activeSession
        ai.account.store.saveSessions(listOf(chat.copy(trashedAt = 1)))
        days = -1
        assertEquals(chat.id, controller().account.trash.single().id)
        days = 0
        assertEquals(chat.id, controller().account.trash.single().id)
        days = 7
        assertTrue(controller().account.trash.isEmpty())
        days = 0
        ai = controller()
        ai.send("two")
        ai.account.deleteSession(ai.activeSessionId)
        assertTrue(ai.account.store.loadSessions().isEmpty())
    }

    @Test fun restartMarksGenerationAsInterrupted() {
        ai.send("still running")
        val restored = controller()
        assertFalse(restored.streaming)
        assertFalse(restored.activeSession.generating)
        assertEquals("ai_interrupted", restored.activeSession.turns.last().error)
        assertEquals(2, controller().activeSession.turns.size)
    }

    @Test fun failedHistoryWritePreservesDraftAndDoesNotSend() {
        fs.createDirectories(dir / "sessions.json")
        ai.draft = "keep me"
        ai.attach(ai.activeSessionId, AiAttachment(base64Data = "png"))
        assertFalse(ai.send(ai.draft, ai.attachments))
        assertNotNull(ai.account.historyNotice)
        assertEquals("keep me", ai.draft)
        assertEquals("png", ai.attachments.single().base64Data)
        assertTrue(calls.isEmpty())
        assertTrue(ai.account.sessions.isEmpty())
    }

    @Test fun brokenHistoryIsKeptByteForByteOnNextSend() {
        val broken = """{"sessions":[{"title":"damaged"}]}"""
        fs.write(dir / "sessions.json") { writeUtf8(broken) }
        ai = controller()
        assertNotNull(ai.account.historyNotice)
        assertTrue(ai.send("new question"))
        assertTrue(fs.list(dir).any { fs.read(it) { readUtf8() } == broken })
        assertEquals("new question", ai.account.store.loadSessions().single().turns.single().text)
    }

    @Test fun independentSearchSecretNeverBecomesAProviderKeyOrAppearsInExport() {
        assertFalse(ai.useSearch)
        ai.toggleSearch()
        assertFalse(ai.send("question"))
        assertTrue(calls.isEmpty())
        assertTrue(ai.account.saveSearchKey("only-search"))
        assertTrue(ai.account.hasSearchKey)
        assertEquals("only-search", searchKeys.get("deepseek"))
        assertNull(keys.get("deepseek"))
        assertFalse(ai.account.exportConfigJson(includeKeys = true).contains("only-search"))
        assertTrue(ai.send("question"))
        calls.single().answer("reply")
        assertTrue(ai.useSearch)
        val previous = ai.activeSessionId
        ai.draft = "not sent"
        ai.attach(previous, AiAttachment(base64Data = "image"))
        ai.newSession()
        assertFalse(ai.useSearch)
        ai = controller()
        assertEquals(previous, ai.activeSessionId)
        assertTrue(ai.useSearch)
        assertEquals("not sent", ai.draft)
        assertEquals("image", ai.attachments.single().base64Data)
        ai.account.clearAllSettings()
        assertNull(searchKeys.get("deepseek"))
    }

    @Test fun cancelledPickerAndDeletedSessionsCannotAdoptLateFiles() {
        val id = ai.activeSessionId
        val ticket = ai.pdfTicket(id)
        val second = ai.account.Chat()
        ai.draft = "same conversation"
        second.discardEmptyDraft()
        assertEquals("same conversation", ai.draft)
        ai.discardEmptyDraft()
        var released = 0
        ai.importPdf(id, ticket, dir / "untouched") { released++ }
        assertEquals(1, released)
        assertNull(ai.pdf)
        assertNull(ai.liveError)
        ai.send("question")
        val session = ai.activeSessionId
        val pending = ai.pdfTicket(session)
        ai.account.deleteSession(session)
        ai.restoreSession(session)
        ai.importPdf(session, pending, dir / "untouched") { released++ }
        assertEquals(2, released)
        assertNull(ai.liveError)
        assertFalse(ai.importing)
    }

    @Test fun acceptedPdfStaysAvailableForFollowUpsUntilPermanentDeletion() {
        val source = dir / "paper.pdf"
        val docx = checkNotNull(platform.Foundation.NSBundle.mainBundle.pathForResource("imports", ofType = null)) + "/mixed.docx"
        assertTrue(com.xnotes.nativelibs.Docx.convert(docx, source.toString()))
        val id = ai.activeSessionId
        ai.importPdf(id, ai.pdfTicket(id), source)
        val pdf = assertNotNull(ai.pdf)
        assertTrue(fs.exists(source))
        assertTrue(ai.send(""))
        assertNull(ai.pdf)
        calls.single().answer("reply")
        ai = controller()
        assertEquals(pdf, ai.activeSession.turns.first().pdf)
        ai.account.deleteSession(id)
        assertEquals(1, fs.list(dir / "pdfs").size)
        ai.account.deleteSession(id, ai.account.trash.single().trashedAt)
        assertTrue(fs.list(dir / "pdfs").isEmpty())
        assertTrue(fs.exists(source))
    }

    @Test fun panesHaveIndependentBlankDraftsAndShareOnlySelectedHistory() {
        val other = ai.account.Chat(openLatest = false)
        val first = ai.activeSessionId
        val second = other.activeSessionId
        assertNotEquals(first, second)
        ai.draft = "window one"
        other.draft = "window two"
        val picker = ai.pdfTicket(first)
        other.newSession()
        assertEquals("window one", ai.draft)
        assertSame(picker, ai.pdfTicket(first))
        assertTrue(ai.send(ai.draft))
        assertTrue(other.activeSession.turns.isEmpty())
        other.selectSession(first)
        assertTrue(other.streaming)
        other.draft = "same chat"
        assertEquals("same chat", ai.draft)
        calls.single().answer("answer")
        assertFalse(other.streaming)
        ai.account.deleteSession(first)
        assertTrue(other.activeSession.turns.isEmpty())
        other.draft = "private new question"
        ai.restoreSession(first)
        assertEquals("private new question", other.draft)
        assertEquals("same chat", ai.draft)
    }

    @Test fun switchingFromBlankInvalidatesTheFilesAndAllLateInputs() {
        assertTrue(ai.send("1"))
        calls.single().answer("reply")
        val existing = ai.activeSessionId
        val old = ai.newSession().id
        val source = dir / "paper.pdf"
        val docx = checkNotNull(platform.Foundation.NSBundle.mainBundle.pathForResource("imports", ofType = null)) + "/mixed.docx"
        assertTrue(com.xnotes.nativelibs.Docx.convert(docx, source.toString()))
        ai.importPdf(old, ai.pdfTicket(old), source)
        assertNotNull(ai.pdf)
        val ticket = ai.pdfTicket(old)
        ai.draft = "abandoned"
        ai.selectSession(existing)
        ai.account.deleteSession(existing)
        ai.attach(old, AiAttachment(base64Data = "stale"))
        ai.importPdf(old, ticket, source)
        assertNotEquals(old, ai.activeSessionId)
        assertTrue(ai.draft.isEmpty() && ai.attachments.isEmpty())
        assertNull(ai.pdf)
        assertTrue(fs.list(dir / "pdfs").isEmpty())
    }

    @Test fun onlyCompletedPairsGoIntoTheNextRequest() {
        ai.send("first")
        calls.last().answer("ok")
        ai.send("skip")
        ai.stop()
        ai.send("fail")
        calls.last().emit(AiStreamEvent.Failed("unavailable", 503))
        ai.send("next")
        assertEquals(listOf("first", "ok", "next"), sent.last().messages.map { it.text })
        assertEquals(listOf("user", "assistant", "user"), sent.last().messages.map { it.role })
    }

    @Test fun emptyDraftAndLateScreenshotStayOutOfNewChat() {
        val id = ai.newSession().id
        ai.draft = "unsent"
        ai.attach(id, AiAttachment(base64Data = "png"))
        ai.discardEmptyDraft()
        ai.attach(id, AiAttachment(base64Data = "late"))
        assertTrue(ai.attachments.isEmpty())
        assertTrue(ai.draft.isEmpty())
        ai.newSession()
        assertTrue(ai.account.store.loadSessions().isEmpty())
    }
}

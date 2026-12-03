package app.kithline.engine

import app.kithline.model.Content
import app.kithline.model.ContactCode
import app.kithline.testing.FakePeerNetwork
import app.kithline.testing.TestRelay
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

/** Clients with no server at all, sharing one test relay and a stand-in for direct connections. */
class RelayWorld : AutoCloseable {
    val relay = TestRelay()
    val peers = FakePeerNetwork()
    private val directory = Files.createTempDirectory("kl-relay").toFile()
    private val clients = mutableListOf<Client>()

    fun client(name: String): Client {
        val client = Client(name, directory.resolve("client-${clients.size}"))
        clients.add(client)
        client.engine.saveRelaySettings(RelaySettings(relays = listOf(relay.url)))
        client.engine.peerFiles.links = peers.factory()
        runBlocking { client.engine.registerWithoutServer(name, "$name's phone") }
        return client
    }

    override fun close() {
        clients.forEach { it.close() }
        relay.close()
        directory.deleteRecursively()
    }
}

/** As if the other person's code had been scanned. */
fun Client.addByCode(other: Client): AddedContact = runBlocking {
    engine.contacts.addFromCode(ContactCode.parse(other.engine.contacts.myCode().toUri())!!, scannedInPerson = true)
}

/** The texts in a conversation, whether with one person or a group. */
fun Client.textsIn(conversationId: String): List<String> =
    chats.messages(conversationId).filter { it.system == null }.mapNotNull { (it.content as? Content.Text)?.text }

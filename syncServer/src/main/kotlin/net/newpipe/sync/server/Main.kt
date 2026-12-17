/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync.server

import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.system.exitProcess

private const val USAGE = """Usage:
  newpipe-sync-server                         start the server
  newpipe-sync-server add-user NAME           create an account
  newpipe-sync-server set-password NAME       change a password and sign out all devices
  newpipe-sync-server delete-user NAME        delete an account with everything in it

Passwords are read from the terminal or from standard input.

Environment:
  NEWPIPE_SYNC_HOST          address to listen on (default 127.0.0.1)
  NEWPIPE_SYNC_PORT          port to listen on (default 8787)
  NEWPIPE_SYNC_DATA          data folder (default ./data)
  NEWPIPE_SYNC_REGISTRATION  first: only the first account can be created from the apps (default)
                             open: anybody who can reach the server can create an account
                             closed: accounts can only be created with add-user"""

fun main(args: Array<String>) {
    val env = System.getenv()
    val storage = Storage(Path.of(env["NEWPIPE_SYNC_DATA"] ?: "data", "sync.db"))

    when {
        args.isEmpty() -> serve(storage, env)

        args.size == 2 && args[0] == "add-user" -> {
            val password = readPassword()
            Server.checkNewAccount(args[1], password)?.let(::fail)
            storage.createUser(args[1], password) ?: fail("This username is already taken")
            println("Created ${args[1]}")
        }

        args.size == 2 && args[0] == "set-password" -> {
            val password = readPassword()
            Server.checkNewAccount(args[1], password)?.let(::fail)
            if (!storage.setPassword(args[1], password)) fail("There is no user ${args[1]}")
            println("Changed the password of ${args[1]}")
        }

        args.size == 2 && args[0] == "delete-user" -> {
            if (!storage.deleteUser(args[1])) fail("There is no user ${args[1]}")
            println("Deleted ${args[1]}")
        }

        else -> fail(USAGE)
    }
}

private fun serve(storage: Storage, env: Map<String, String>) {
    val registration = env["NEWPIPE_SYNC_REGISTRATION"]?.let { value ->
        Registration.entries.find { it.name.equals(value, ignoreCase = true) } ?: fail(USAGE)
    } ?: Registration.FIRST
    val address = InetSocketAddress(
        env["NEWPIPE_SYNC_HOST"] ?: "127.0.0.1",
        env["NEWPIPE_SYNC_PORT"]?.toInt() ?: 8787
    )
    val server = Server(storage, registration, address)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            server.close()
            storage.close()
        }
    )
    server.start()
    println("NewPipe sync server listening on ${address.hostString}:${server.port}")
}

private fun readPassword(): String =
    System.console()?.readPassword("Password: ")?.concatToString()
        ?: readlnOrNull()
        ?: fail("No password given")

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}

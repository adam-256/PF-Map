package com.pfmap.agent

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "build-places" -> BuildPlaces.run(args.drop(1))
        else -> println("cloud-wandering-agent")
    }
}

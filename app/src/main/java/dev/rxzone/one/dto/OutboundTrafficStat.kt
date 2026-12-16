package dev.rxzone.one.dto

data class OutboundTrafficStat(
    val tag: String,
    val direction: String,
    val value: Long,
)
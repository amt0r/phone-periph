package com.phoneperiph.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "paired_devices")
data class PairedDevice(
    @PrimaryKey val id: String,
    val name: String,
    val secret: String,
    val lastEndpoint: String?,
    val lastTransport: String?,
    val lastSeen: Long
)

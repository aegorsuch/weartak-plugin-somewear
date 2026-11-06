package com.weartak.plugin.somewearlabs

// One outbound parcel/channel, scoped by its owning authenticated connection.
// Tracks observations only; it does not authorize a send or aggregate composite delivery.
internal class SomewearParcelReceipt(private val parcelId: Long, private val channel: Int) {
    var writeAccepted: Boolean? = null
        private set
    var reportedStatus: Int? = null
        private set
    var reportedError: Int? = null
        private set

    init {
        require(parcelId in 0..0xffffffffL) { "Invalid receipt parcel ID" }
        require(channel in setOf(1, 2, 6)) { "Unsupported receipt channel" }
    }

    val terminal: Boolean get() = reportedStatus in setOf(3, 4, 6, 7)
    val deliveryReported: Boolean get() = reportedStatus == 3 && reportedError == 0

    fun onWriteCompleted(accepted: Boolean) {
        writeAccepted = accepted
    }

    fun onReport(parcel: SomewearWire.Parcel) {
        require(parcel.id == parcelId) { "Receipt parcel ID mismatch" }
        require(parcel.channel == channel) { "Receipt channel mismatch" }
        require(parcel.status in 0..9) { "Unknown parcel receipt status" }
        require(parcel.errorCode in 0..4) { "Unknown parcel receipt error" }
        // Reports can precede the write callback, and retries can follow channel errors.
        reportedStatus = parcel.status
        reportedError = parcel.errorCode
    }
}

package blbl.cat3399.core.api

import java.io.IOException

class BiliApiException(
    val apiCode: Int,
    val apiMessage: String,
    cause: Throwable? = null,
) : IOException("Bili API code=$apiCode message=$apiMessage", cause)


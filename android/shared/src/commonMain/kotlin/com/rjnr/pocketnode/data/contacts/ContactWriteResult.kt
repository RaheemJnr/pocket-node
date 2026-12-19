package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.data.storage.ContactRow

/**
 * Outcome of a [ContactRepository] write. A sealed type rather than Kotlin's
 * `Result`, which does not bridge to Swift. Validation failures come back as
 * [Failure]; a storage failure (an unreadable database) is not a validation
 * outcome and is thrown by the call instead.
 */
sealed class ContactWriteResult {
    /** [row] is the row as written; for a delete, the row that was removed. */
    data class Success(val row: ContactRow) : ContactWriteResult()
    data class Failure(val error: ContactRepository.ContactError) : ContactWriteResult()
}

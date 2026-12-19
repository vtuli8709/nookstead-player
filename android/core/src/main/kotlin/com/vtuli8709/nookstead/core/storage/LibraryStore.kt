package com.vtuli8709.nookstead.core.storage

import com.vtuli8709.nookstead.core.model.Library

/** Persistence for this device's own copy of the library. */
interface LibraryStore {
    fun load(): Library
    fun save(library: Library)
}

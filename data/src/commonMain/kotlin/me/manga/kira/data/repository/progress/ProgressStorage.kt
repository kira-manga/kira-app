package me.manga.kira.data.repository.progress

import me.manga.kira.data.local.dao.BackupDao
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.dao.ReaderProgressDao

/** Progress aggregate storage; `reader_work_state` / `reader_chapter_state` stay independent of `saved_manga`. */
class ProgressStorage(
    internal val progress: ReaderProgressDao,
    internal val manga: MangaDao,
    internal val chapters: ChapterDao,
    internal val savedCatalog: BackupDao,
)

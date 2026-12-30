package com.whiteboard2.server.sync

import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK

/** SQL list of the source kinds that hold course data instead of a PDF. */
const val COURSE_KINDS_SQL = "('$KIND_COURSE_CHAPTER', '$KIND_COURSE_CHECK')"

fun isCourseKind(kind: String): Boolean = kind == KIND_COURSE_CHAPTER || kind == KIND_COURSE_CHECK

/** Tombstones the older blobs of a course item. Args: deleted_at, source, notebook_id, external_source_id, new sha256. */
const val REPLACE_COURSE_SOURCE_SQL = """
    UPDATE sources SET deleted_at = ?
    WHERE source = ? AND notebook_id = ? AND external_source_id = ? AND external_source_id <> '' AND sha256 <> ?
      AND deleted_at = 0 AND kind IN $COURSE_KINDS_SQL
"""

/** Finds a live, different blob of a course item. Args: source, notebook_id, external_source_id, sha256. */
const val OTHER_COURSE_SOURCE_SQL = """
    SELECT 1 FROM sources
    WHERE source = ? AND notebook_id = ? AND external_source_id = ? AND external_source_id <> '' AND sha256 <> ?
      AND deleted_at = 0 AND kind IN $COURSE_KINDS_SQL
"""

/** A course blob can't be opened as a PDF, so it is never the active source. Args: source, notebook id. */
const val CLEAR_COURSE_ACTIVE_SOURCE_SQL = """
    UPDATE notebooks SET active_source_sha256 = ''
    WHERE source = ? AND id = ? AND EXISTS (
        SELECT 1 FROM sources s
        WHERE s.source = notebooks.source AND s.notebook_id = notebooks.id
          AND s.sha256 = notebooks.active_source_sha256 AND s.kind IN $COURSE_KINDS_SQL
    )
"""

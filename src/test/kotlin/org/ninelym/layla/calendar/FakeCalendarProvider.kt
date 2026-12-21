package org.ninelym.layla.calendar

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.CalendarContract.AUTHORITY
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders

/**
 * A minimal in-memory stand-in for the system calendar provider (authority `com.android.calendar`),
 * backed by SQLite: calendars, events, reminders, and instances (non-recurring events overlapping
 * the requested window).
 */
class FakeCalendarProvider : ContentProvider() {

    private lateinit var helper: SQLiteOpenHelper
    private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(AUTHORITY, "calendars", CALENDARS)
        addURI(AUTHORITY, "events", EVENTS)
        addURI(AUTHORITY, "events/#", EVENT_ID)
        addURI(AUTHORITY, "reminders", REMINDERS)
        addURI(AUTHORITY, "instances/when/#/#", INSTANCES)
    }

    val db: SQLiteDatabase get() = helper.writableDatabase

    override fun onCreate(): Boolean {
        helper = object : SQLiteOpenHelper(context, null, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE calendars (_id INTEGER PRIMARY KEY AUTOINCREMENT, ${Calendars.CALENDAR_DISPLAY_NAME} TEXT, " +
                        "${Calendars.ACCOUNT_NAME} TEXT, ${Calendars.CALENDAR_COLOR} INTEGER, ${Calendars.CALENDAR_ACCESS_LEVEL} INTEGER, " +
                        "${Calendars.OWNER_ACCOUNT} TEXT, ${Calendars.IS_PRIMARY} INTEGER)"
                )
                db.execSQL(
                    "CREATE TABLE events (_id INTEGER PRIMARY KEY AUTOINCREMENT, ${Events.CALENDAR_ID} INTEGER NOT NULL, " +
                        "${Events.TITLE} TEXT, ${Events.DESCRIPTION} TEXT, ${Events.DTSTART} INTEGER, ${Events.DTEND} INTEGER, " +
                        "${Events.EVENT_LOCATION} TEXT, ${Events.EVENT_TIMEZONE} TEXT, ${Events.AVAILABILITY} INTEGER DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE TABLE reminders (_id INTEGER PRIMARY KEY AUTOINCREMENT, ${Reminders.EVENT_ID} INTEGER, " +
                        "${Reminders.MINUTES} INTEGER, ${Reminders.METHOD} INTEGER)"
                )
                db.execSQL(
                    "CREATE VIEW instances AS SELECT _id AS ${Instances.EVENT_ID}, ${Events.CALENDAR_ID}, ${Events.TITLE}, " +
                        "${Events.DESCRIPTION}, ${Events.DTSTART} AS ${Instances.BEGIN}, ${Events.DTEND} AS ${Instances.END}, " +
                        "${Events.EVENT_LOCATION}, ${Events.AVAILABILITY} FROM events"
                )
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        return true
    }

    /** Adds a calendar; returns its id. */
    fun addCalendar(name: String, account: String, owner: String, accessLevel: Int, primary: Boolean = false): Long =
        db.insert("calendars", null, ContentValues().apply {
            put(Calendars.CALENDAR_DISPLAY_NAME, name)
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.OWNER_ACCOUNT, owner)
            put(Calendars.CALENDAR_ACCESS_LEVEL, accessLevel)
            put(Calendars.CALENDAR_COLOR, 0xFF00FF00.toInt())
            put(Calendars.IS_PRIMARY, if (primary) 1 else 0)
        })

    /** Adds an event directly; returns its id. */
    fun addEvent(calendarId: Long, title: String, start: Long, end: Long, availability: Int = Events.AVAILABILITY_BUSY): Long =
        db.insert("events", null, ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId)
            put(Events.TITLE, title)
            put(Events.DTSTART, start)
            put(Events.DTEND, end)
            put(Events.AVAILABILITY, availability)
        })

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        when (matcher.match(uri)) {
            CALENDARS -> db.query("calendars", projection, selection, selectionArgs, null, null, sortOrder)
            EVENTS -> db.query("events", projection, selection, selectionArgs, null, null, sortOrder)
            EVENT_ID -> db.query("events", projection, "_id = ?", arrayOf(ContentUris.parseId(uri).toString()), null, null, sortOrder)
            REMINDERS -> db.query("reminders", projection, selection, selectionArgs, null, null, sortOrder)
            INSTANCES -> {
                val begin = uri.pathSegments[2]
                val end = uri.pathSegments[3]
                val window = "${Instances.BEGIN} < ? AND ${Instances.END} > ?"
                val where = if (selection.isNullOrBlank()) window else "($selection) AND $window"
                val args = (selectionArgs?.toList() ?: emptyList()) + listOf(end, begin)
                db.query("instances", projection, where, args.toTypedArray(), null, null, sortOrder)
            }
            else -> null
        }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val table = when (matcher.match(uri)) {
            EVENTS -> "events"
            REMINDERS -> "reminders"
            CALENDARS -> "calendars"
            else -> return null
        }
        val id = db.insert(table, null, values)
        return if (id < 0) null else ContentUris.withAppendedId(uri, id)
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        when (matcher.match(uri)) {
            EVENT_ID -> db.update("events", values, "_id = ?", arrayOf(ContentUris.parseId(uri).toString()))
            else -> 0
        }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        when (matcher.match(uri)) {
            EVENT_ID -> db.delete("events", "_id = ?", arrayOf(ContentUris.parseId(uri).toString()))
            REMINDERS -> db.delete("reminders", selection, selectionArgs)
            else -> 0
        }

    override fun getType(uri: Uri): String? = null

    private companion object {
        const val CALENDARS = 1
        const val EVENTS = 2
        const val EVENT_ID = 3
        const val REMINDERS = 4
        const val INSTANCES = 5
    }
}

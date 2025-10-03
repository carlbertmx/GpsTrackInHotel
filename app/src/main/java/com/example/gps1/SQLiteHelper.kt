package com.example.gps1

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.location.Location
import android.util.Log

class SQLiteHelper(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val TAG = "SQLiteHelper"
        private const val DATABASE_NAME = "gps_tracking.db"
        private const val DATABASE_VERSION = 3

        // Tablas
        const val TABLE_TRACKS = "tracks"
        const val TABLE_POINTS = "track_points"

        // Tracks columns
        const val TRACK_ID = "id"
        const val TRACK_START_TIME = "start_time"
        const val TRACK_END_TIME = "end_time"
        const val TRACK_MODE = "mode"
        const val TRACK_DISTANCE = "distance"
        const val TRACK_MAX_SPEED = "max_speed"
        const val TRACK_AVG_SPEED = "avg_speed"
        const val TRACK_POINT_COUNT = "point_count"

        // Track points columns
        const val POINT_ID = "id"
        const val POINT_TRACK_ID = "track_id"
        const val POINT_LAT = "latitude"
        const val POINT_LON = "longitude"
        const val POINT_ALT = "altitude"
        const val POINT_ACCURACY = "accuracy"
        const val POINT_SPEED = "speed"
        const val POINT_BEARING = "bearing"
        const val POINT_TIMESTAMP = "timestamp"
    }

    override fun onCreate(db: SQLiteDatabase) {
        createSchema(db)
        Log.d(TAG, "Database created with version $DATABASE_VERSION")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Log.d(TAG, "Upgrading database from version $oldVersion to $newVersion")
        recreateDatabase(db)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Log.w(TAG, "Database downgrade from $oldVersion to $newVersion - recreating")
        recreateDatabase(db)
    }

    private fun createSchema(db: SQLiteDatabase) {
        val createTracks = """
            CREATE TABLE $TABLE_TRACKS (
                $TRACK_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $TRACK_START_TIME INTEGER NOT NULL,
                $TRACK_END_TIME INTEGER,
                $TRACK_MODE TEXT,
                $TRACK_DISTANCE REAL DEFAULT 0,
                $TRACK_MAX_SPEED REAL DEFAULT 0,
                $TRACK_AVG_SPEED REAL DEFAULT 0,
                $TRACK_POINT_COUNT INTEGER DEFAULT 0
            );
        """.trimIndent()

        val createPoints = """
            CREATE TABLE $TABLE_POINTS (
                $POINT_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $POINT_TRACK_ID INTEGER NOT NULL,
                $POINT_LAT REAL NOT NULL,
                $POINT_LON REAL NOT NULL,
                $POINT_ALT REAL,
                $POINT_ACCURACY REAL,
                $POINT_SPEED REAL,
                $POINT_BEARING REAL,
                $POINT_TIMESTAMP INTEGER NOT NULL,
                FOREIGN KEY($POINT_TRACK_ID) REFERENCES $TABLE_TRACKS($TRACK_ID) ON DELETE CASCADE
            );
        """.trimIndent()

        db.execSQL(createTracks)
        db.execSQL(createPoints)
        db.execSQL("CREATE INDEX idx_points_track_id ON $TABLE_POINTS($POINT_TRACK_ID);")
        db.execSQL("CREATE INDEX idx_points_timestamp ON $TABLE_POINTS($POINT_TIMESTAMP);")
        db.execSQL("CREATE INDEX idx_tracks_start_time ON $TABLE_TRACKS($TRACK_START_TIME);")
    }

    private fun recreateDatabase(db: SQLiteDatabase) {
        try {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_POINTS")
            db.execSQL("DROP TABLE IF EXISTS $TABLE_TRACKS")
            createSchema(db)
        } catch (e: SQLiteException) {
            Log.e(TAG, "Error recreating database: ${e.message}")
            throw e
        }
    }

    fun createNewTrack(startTime: Long, mode: String): Long {
        return try {
            val values = ContentValues().apply {
                put(TRACK_START_TIME, startTime)
                put(TRACK_MODE, mode)
            }
            writableDatabase.insert(TABLE_TRACKS, null, values).also {
                if (it == -1L) Log.e(TAG, "Failed to create new track")
            }
        } catch (e: SQLiteException) {
            Log.e(TAG, "Error creating new track: ${e.message}")
            -1L
        }
    }

    fun updateTrack(trackId: Long, endTime: Long, totalDistance: Float, maxSpeed: Float, avgSpeed: Float) {
        if (trackId == -1L) return

        try {
            val values = ContentValues().apply {
                put(TRACK_END_TIME, endTime)
                put(TRACK_DISTANCE, totalDistance)
                put(TRACK_MAX_SPEED, maxSpeed)
                put(TRACK_AVG_SPEED, avgSpeed)
            }
            writableDatabase.update(TABLE_TRACKS, values, "$TRACK_ID = ?", arrayOf(trackId.toString()))
        } catch (e: SQLiteException) {
            Log.e(TAG, "Error updating track: ${e.message}")
        }
    }

    fun insertTrackPointsBulk(trackId: Long, points: List<Pair<Long, Location>>) {
        if (trackId == -1L || points.isEmpty()) return

        val db = writableDatabase
        db.beginTransaction()
        try {
            val sql = """
                INSERT INTO $TABLE_POINTS 
                ($POINT_TRACK_ID, $POINT_LAT, $POINT_LON, $POINT_ALT, $POINT_ACCURACY, 
                 $POINT_SPEED, $POINT_BEARING, $POINT_TIMESTAMP) 
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()

            val statement = db.compileStatement(sql)

            points.forEach { (timestamp, loc) ->
                statement.clearBindings()
                statement.bindLong(1, trackId)
                statement.bindDouble(2, loc.latitude)
                statement.bindDouble(3, loc.longitude)
                statement.bindDouble(4, loc.altitude)
                statement.bindDouble(5, loc.accuracy.toDouble())
                statement.bindDouble(6, loc.speed.toDouble())
                statement.bindDouble(7, if (loc.hasBearing()) loc.bearing.toDouble() else 0.0)
                statement.bindLong(8, timestamp)
                statement.executeInsert()
            }

            db.execSQL("UPDATE $TABLE_TRACKS SET $TRACK_POINT_COUNT = $TRACK_POINT_COUNT + ? WHERE $TRACK_ID = ?",
                arrayOf(points.size, trackId))
            db.setTransactionSuccessful()
            Log.d(TAG, "Inserted ${points.size} track points for track $trackId")

        } catch (e: SQLiteException) {
            Log.e(TAG, "Error inserting track points: ${e.message}")
        } finally {
            db.endTransaction()
        }
    }

    fun closeSafely() {
        try {
            close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing database: ${e.message}")
        }
    }
}
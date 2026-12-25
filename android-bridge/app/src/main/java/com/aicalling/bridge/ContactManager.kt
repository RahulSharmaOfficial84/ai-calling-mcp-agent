package com.aicalling.bridge

import android.content.ContentProviderOperation
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log

/**
 * ContactManager
 * - Checks if a phone number exists in the Android address book (Rule 01 Safeguard).
 * - Auto-saves interested leads into Google Contacts as "Lead - <Business Name>" with notes.
 */
object ContactManager {

    private const val TAG = "ContactManager"

    fun isNumberSaved(context: Context, phoneNumber: String): Boolean {
        return lookupContactName(context, phoneNumber) != null
    }

    fun lookupContactName(context: Context, phoneNumber: String): String? {
        val cleaned = phoneNumber.trim()
        if (cleaned.isEmpty()) return null
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(cleaned)
        )
        val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)
        return try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else {
                    null
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "READ_CONTACTS permission missing", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error querying contacts", e)
            null
        }
    }

    fun saveLeadContact(
        context: Context,
        displayName: String,
        phoneNumber: String,
        notes: String = ""
    ): Boolean {
        val normalizedName = if (displayName.startsWith("Lead - ")) {
            displayName.trim()
        } else {
            "Lead - ${displayName.trim()}"
        }
        val cleanedPhone = phoneNumber.trim()
        if (cleanedPhone.isEmpty()) return false

        // Avoid duplicate contact creation if already saved
        if (isNumberSaved(context, cleanedPhone)) {
            Log.i(TAG, "Contact already exists for $cleanedPhone; skipping duplicate insert.")
            return true
        }

        val ops = ArrayList<ContentProviderOperation>()
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                )
                .withValue(
                    ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                    normalizedName
                )
                .build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                )
                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, cleanedPhone)
                .withValue(
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                )
                .build()
        )
        if (notes.isNotBlank()) {
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
                    )
                    .withValue(ContactsContract.CommonDataKinds.Note.NOTE, notes.trim())
                    .build()
            )
        }

        return try {
            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            Log.i(TAG, "Saved contact '$normalizedName' ($cleanedPhone)")
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "WRITE_CONTACTS permission missing", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving lead contact", e)
            false
        }
    }
}

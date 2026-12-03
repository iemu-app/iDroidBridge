// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.bubbles;

import android.graphics.drawable.Icon;
import android.os.Parcel;
import android.os.Parcelable;

import com.android.users.UserType;

/**
 * One bubble as WM Shell tells its bubble bar about it (.../shared/bubbles/BubbleInfo.java):
 * the same fields in the same order on the parcel.
 */
public final class BubbleInfo implements Parcelable {
    private final String mKey;
    private final int mFlags;
    private final String mShortcutId;
    private final Icon mIcon;
    private final int mUserId;
    private final String mPackageName;
    private final String mTitle;
    private final String mAppName;
    private final boolean mIsImportantConversation;
    private final ParcelableFlyoutMessage mFlyoutMessage;
    private final boolean mIsApp;
    private final boolean mIsChat;
    private final UserType mUserType;

    private BubbleInfo(Parcel source) {
        mKey = source.readString();
        mFlags = source.readInt();
        mShortcutId = source.readString();
        mIcon = source.readTypedObject(Icon.CREATOR);
        mUserId = source.readInt();
        mPackageName = source.readString();
        mTitle = source.readString();
        mAppName = source.readString();
        mIsImportantConversation = source.readBoolean();
        mFlyoutMessage = source.readParcelable(
                ParcelableFlyoutMessage.class.getClassLoader(), ParcelableFlyoutMessage.class);
        mIsApp = source.readBoolean();
        mIsChat = source.readBoolean();
        mUserType = source.readParcelable(UserType.class.getClassLoader(), UserType.class);
    }

    /** The bubble's key: a notification's, or an app bubble's of Shell's making. */
    public String getKey() {
        return mKey;
    }

    public int getUserId() {
        return mUserId;
    }

    public String getPackageName() {
        return mPackageName;
    }

    /** A conversation's title; null for an app bubble. */
    public String getTitle() {
        return mTitle;
    }

    public String getAppName() {
        return mAppName;
    }

    /** Whether the bubble is an app's own (an app bubble), not a notification's. */
    public boolean isApp() {
        return mIsApp;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel parcel, int flags) {
        parcel.writeString(mKey);
        parcel.writeInt(mFlags);
        parcel.writeString(mShortcutId);
        parcel.writeTypedObject(mIcon, flags);
        parcel.writeInt(mUserId);
        parcel.writeString(mPackageName);
        parcel.writeString(mTitle);
        parcel.writeString(mAppName);
        parcel.writeBoolean(mIsImportantConversation);
        parcel.writeParcelable(mFlyoutMessage, flags);
        parcel.writeBoolean(mIsApp);
        parcel.writeBoolean(mIsChat);
        parcel.writeParcelable(mUserType, flags);
    }

    public static final Creator<BubbleInfo> CREATOR = new Creator<>() {
        @Override
        public BubbleInfo createFromParcel(Parcel source) {
            return new BubbleInfo(source);
        }

        @Override
        public BubbleInfo[] newArray(int size) {
            return new BubbleInfo[size];
        }
    };
}

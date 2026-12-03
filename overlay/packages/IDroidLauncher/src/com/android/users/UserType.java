// SPDX-License-Identifier: Apache-2.0
package com.android.users;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * The kind of a bubble's profile (an enum of SystemUI's usertypelib), as its
 * parcel carries it: the constant's name.
 */
public final class UserType implements Parcelable {
    private final String mName;

    private UserType(String name) {
        mName = name;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(mName);
    }

    public static final Creator<UserType> CREATOR = new Creator<>() {
        @Override
        public UserType createFromParcel(Parcel source) {
            return new UserType(source.readString());
        }

        @Override
        public UserType[] newArray(int size) {
            return new UserType[size];
        }
    };
}

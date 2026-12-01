// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.util.Log;

import java.io.FileOutputStream;
import java.io.IOException;
import java.util.function.BiConsumer;

/**
 * `createPrintDocumentAdapter`: the device lays the page out on pages of the
 * size the print dialog picked and makes the PDF ("print", answered with
 * PRINTED), which goes to the print system as it is.
 */
final class Printing extends PrintDocumentAdapter {
    /** Asks the device for the PDF of pages `width` by `height` points; the answer comes to `written`. */
    interface Requester {
        void request(double width, double height, BiConsumer<byte[], String> written);
    }

    private static final double POINTS_PER_MIL = 72.0 / 1000.0;

    private final String mName;
    private final Requester mRequester;
    private PrintAttributes mAttributes;

    Printing(String name, Requester requester) {
        mName = name == null || name.isEmpty() ? "page" : name;
        mRequester = requester;
    }

    @Override
    public void onLayout(PrintAttributes oldAttributes, PrintAttributes newAttributes,
            CancellationSignal cancellationSignal, LayoutResultCallback callback, Bundle extras) {
        mAttributes = newAttributes;
        PrintDocumentInfo info = new PrintDocumentInfo.Builder(mName)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                .build();
        callback.onLayoutFinished(info, oldAttributes == null || !newAttributes.equals(oldAttributes));
    }

    @Override
    public void onWrite(PageRange[] pages, ParcelFileDescriptor destination, CancellationSignal cancellationSignal,
            WriteResultCallback callback) {
        PrintAttributes.MediaSize size = mAttributes == null ? null : mAttributes.getMediaSize();
        if (size == null) size = PrintAttributes.MediaSize.NA_LETTER;
        double width = size.getWidthMils() * POINTS_PER_MIL;
        double height = size.getHeightMils() * POINTS_PER_MIL;
        if (!size.isPortrait()) {
            double swap = width;
            width = height;
            height = swap;
        }
        mRequester.request(width, height, (pdf, failure) -> {
            if (cancellationSignal != null && cancellationSignal.isCanceled()) {
                callback.onWriteCancelled();
                return;
            }
            if (pdf == null) {
                callback.onWriteFailed(failure);
                return;
            }
            try (FileOutputStream out = new FileOutputStream(destination.getFileDescriptor())) {
                out.write(pdf);
            } catch (IOException e) {
                Log.w(Host.TAG, "print: " + e);
                callback.onWriteFailed(e.toString());
                return;
            }
            callback.onWriteFinished(new PageRange[] {PageRange.ALL_PAGES});
        });
    }
}

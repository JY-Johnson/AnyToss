package link.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import androidx.core.content.FileProvider;
import java.io.*;
import java.nio.file.Files;
import link.core.ConnectionCode;
import link.core.Nearby;

final class CodePhoto {
    private CodePhoto() {}

    static File create(Context context) throws IOException {
        File dir=new File(context.getCacheDir(),"connection-code");
        Files.createDirectories(dir.toPath());
        return File.createTempFile("photo-",".jpg",dir);
    }

    static Uri uri(Context context,File file){
        return FileProvider.getUriForFile(context,context.getPackageName()+".capture",file);
    }

    static Nearby.Peer read(Context context,Uri uri) throws IOException {
        if(uri==null||!"content".equals(uri.getScheme()))throw new IOException("请使用本地图片");
        BitmapFactory.Options options=new BitmapFactory.Options();
        options.inJustDecodeBounds=true;
        try(InputStream in=context.getContentResolver().openInputStream(uri)){
            BitmapFactory.decodeStream(in,null,options);
        }
        int longest=Math.max(options.outWidth,options.outHeight);
        if(longest<32||longest>32768)throw new IOException("图片尺寸无效");
        options.inJustDecodeBounds=false;
        options.inSampleSize=1;
        while(longest>2048*options.inSampleSize)options.inSampleSize*=2;
        try(InputStream in=context.getContentResolver().openInputStream(uri)){
            Bitmap image=BitmapFactory.decodeStream(in,null,options);
            if(image==null)throw new IOException("图片不可用");
            try{
                int w=image.getWidth(),h=image.getHeight();
                if(w>2048||h>2048)throw new IOException("图片过大");
                int[] pixels=new int[w*h];
                image.getPixels(pixels,0,w,0,0,w,h);
                return ConnectionCode.decode(w,h,pixels);
            }finally{image.recycle();}
        }
    }
}

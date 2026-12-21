package link.core;

import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.io.IOException;
import java.util.Collections;

/** Local contact details only. A code never grants access or starts a transfer. */
public final class ConnectionCode {
    private ConnectionCode() {}
    private static final String PREFIX="AnyToss/2 ";

    static Nearby.Peer parse(String text) throws IOException {
        if(text.length()>210 || !text.startsWith(PREFIX)) throw new IOException("不是随传连接码");
        int space=text.indexOf(' ',PREFIX.length());
        if(space<0)throw new IOException("缺少接收地址");
        Nearby.Peer peer=Nearby.parse(text.substring(PREFIX.length(),space),PREFIX+text.substring(space+1));
        if(peer==null)throw new IOException("接收地址或指纹无效");
        return peer;
    }

    // Each row contains monochrome modules, including ZXing's four-module white margin.
    public static String[] encode(String host,String fingerprint,String name) throws IOException {
        String text=PREFIX+host+" "+fingerprint+" "+Nearby.label(name);
        parse(text);
        try {
            java.util.EnumMap<EncodeHintType,Object> hints=new java.util.EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.CHARACTER_SET,"UTF-8");
            hints.put(EncodeHintType.ERROR_CORRECTION,ErrorCorrectionLevel.M);
            BitMatrix matrix=new QRCodeWriter().encode(text,BarcodeFormat.QR_CODE,0,0,hints);
            String[] rows=new String[matrix.getHeight()];
            for(int y=0;y<rows.length;y++){
                StringBuilder row=new StringBuilder();
                for(int x=0;x<matrix.getWidth();x++)row.append(matrix.get(x,y)?'1':'0');
                rows[y]=row.toString();
            }
            return rows;
        }catch(WriterException e){throw new IOException("无法生成连接码",e);}
    }

    public static Nearby.Peer decode(int width,int height,int[] pixels) throws IOException {
        if(width<32||height<32||width>2048||height>2048||pixels.length!=width*height)
            throw new IOException("图片尺寸无效");
        BinaryBitmap image=new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width,height,pixels)));
        try {
            Result result=new QRCodeReader().decode(image,Collections.singletonMap(DecodeHintType.TRY_HARDER,true));
            return parse(result.getText());
        }catch(ReaderException e){throw new IOException("未识别到连接码，请让二维码完整入镜",e);}
    }
}

package link.core;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Consumer;

/** The outer TLS connection authenticates only the rendezvous service. Lan must authenticate the peer. */
public final class Relay {
    private Relay(){}

    public static Socket join(String endpoint,String room,boolean receiver,Consumer<Socket> register) throws IOException {
        try{
            return join(endpoint,room,receiver,register,SSLContext.getDefault().getSocketFactory(),null);
        }catch(NoSuchAlgorithmException e){
            throw new IOException("系统 TLS 不可用",e);
        }
    }

    static Socket join(String endpoint,String room,boolean receiver,Consumer<Socket> register,
                       SSLSocketFactory factory,SocketAddress override) throws IOException {
        if(endpoint==null||!endpoint.matches("[A-Za-z0-9.-]{1,253}:[1-9][0-9]{0,4}"))
            throw new IOException("请输入中继服务器域名和端口，例如 relay.example.org:4433");
        String host=endpoint.substring(0,endpoint.indexOf(':')).toLowerCase(Locale.ROOT);
        int port=Integer.parseInt(endpoint.substring(endpoint.indexOf(':')+1));
        if(port>65535||host.matches("[0-9.]+"))throw new IOException("请使用有效的中继域名和端口");
        for(String part:host.split("\\.",-1))
            if(!part.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))throw new IOException("中继域名无效");
        if(room==null||!room.matches("[A-Fa-f0-9]{32}"))throw new IOException("请输入 32 位十六进制房间码");

        Socket tcp=new Socket();
        boolean joined=false;
        try{
            register.accept(tcp);
            tcp.connect(override!=null?override:new InetSocketAddress(host,port),10_000);
            tcp.setTcpNoDelay(true);
            SSLSocket outer=(SSLSocket)factory.createSocket(tcp,host,port,true);
            SSLParameters parameters=outer.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            parameters.setProtocols(Arrays.asList(outer.getSupportedProtocols()).contains("TLSv1.3")
                    ?new String[]{"TLSv1.3","TLSv1.2"}:new String[]{"TLSv1.2"});
            outer.setSSLParameters(parameters);
            outer.setSoTimeout(15_000);
            outer.startHandshake();
            String hello=(receiver?"AT1R":"AT1S")+room.toLowerCase(Locale.ROOT);
            outer.getOutputStream().write(hello.getBytes(StandardCharsets.US_ASCII));
            outer.getOutputStream().flush();
            outer.setSoTimeout(125_000);
            if(outer.getInputStream().read()!='+')throw new IOException("房间不可用或已超时，请换一个新房间码重试");
            outer.setSoTimeout(15_000);
            joined=true;
            return outer;
        }finally{
            if(!joined)tcp.close();
        }
    }
}

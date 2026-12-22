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

    /** Joins AT2 rendezvous with P2P candidate exchange, trying direct TCP P2P first and falling back to relay. */
    public static Socket joinWithP2P(String endpoint,String room,boolean receiver,String stunHost,int stunPort,
                                     Consumer<Socket> register) throws IOException {
        try{
            return joinWithP2P(endpoint,room,receiver,stunHost,stunPort,register,SSLContext.getDefault().getSocketFactory(),null);
        }catch(NoSuchAlgorithmException e){
            throw new IOException("系统 TLS 不可用",e);
        }
    }

    static Socket joinWithP2P(String endpoint,String room,boolean receiver,String stunHost,int stunPort,
                              Consumer<Socket> register,SSLSocketFactory factory,SocketAddress override) throws IOException {
        ServerSocket directListener=null;
        String localCandidate="";
        if(receiver){
            try{
                directListener=new ServerSocket(0);
                int localPort=directListener.getLocalPort();
                if(stunHost!=null&&!stunHost.isBlank()){
                    try{
                        HolePunch.PublicEndpoint pub=HolePunch.discover(stunHost,stunPort);
                        localCandidate=pub.ip()+":"+localPort;
                    }catch(IOException ignored){}
                }
                if(localCandidate.isEmpty()){
                    List<String> ips=Lan.interfaces();
                    if(!ips.isEmpty())localCandidate=ips.get(0)+":"+localPort;
                }
            }catch(IOException ignored){
                if(directListener!=null){try{directListener.close();}catch(IOException e){}}
                directListener=null;
            }
        }
        Socket outer=joinRaw(endpoint,room,receiver,true,localCandidate,register,factory,override);
        try{
            String peerLine=readLine(outer.getInputStream(),256);
            if(receiver&&directListener!=null&&!localCandidate.isEmpty()){
                Socket direct=HolePunch.acceptDirectTcp(directListener,room,1200);
                directListener.close();directListener=null;
                if(direct!=null){
                    outer.getOutputStream().write('D');outer.getOutputStream().flush();
                    outer.close();
                    register.accept(direct);
                    return direct;
                }
                outer.getOutputStream().write('R');outer.getOutputStream().flush();
                if(outer.getInputStream().read()=='R')return outer;
                throw new IOException("P2P 协商中断");
            }
            if(!receiver&&peerLine.matches("[0-9.]+:[1-9][0-9]{0,4}")){
                int sep=peerLine.indexOf(':');
                Socket direct=HolePunch.tryDirectTcp(peerLine.substring(0,sep),Integer.parseInt(peerLine.substring(sep+1)),room,1200);
                if(direct!=null){
                    outer.getOutputStream().write('D');outer.getOutputStream().flush();
                    outer.close();
                    register.accept(direct);
                    return direct;
                }
                outer.getOutputStream().write('R');outer.getOutputStream().flush();
                if(outer.getInputStream().read()=='R')return outer;
                throw new IOException("P2P 协商中断");
            }
            outer.getOutputStream().write('R');outer.getOutputStream().flush();
            if(outer.getInputStream().read()=='R')return outer;
            throw new IOException("中继回退握手失败");
        }catch(IOException e){
            try{outer.close();}catch(IOException ignored){}
            throw e;
        }finally{
            if(directListener!=null)try{directListener.close();}catch(IOException ignored){}
        }
    }

    private static String readLine(java.io.InputStream in,int max) throws IOException {
        java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
        for(int i=0;i<max;i++){
            int b=in.read();
            if(b<0)throw new IOException("中继连接已断开");
            if(b=='\n')return out.toString(StandardCharsets.US_ASCII).trim();
            out.write(b);
        }
        throw new IOException("中继候选信息过长");
    }

    static Socket join(String endpoint,String room,boolean receiver,Consumer<Socket> register,
                       SSLSocketFactory factory,SocketAddress override) throws IOException {
        return joinRaw(endpoint,room,receiver,false,"",register,factory,override);
    }

    private static Socket joinRaw(String endpoint,String room,boolean receiver,boolean v2,String candidate,
                                  Consumer<Socket> register,SSLSocketFactory factory,SocketAddress override) throws IOException {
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
            String hello=(v2?"AT2":"AT1")+(receiver?"R":"S")+room.toLowerCase(Locale.ROOT)+(v2?(candidate+"\n"):"");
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

package amp.http;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ServerSocketFactory;
import javax.net.ssl.SSLServerSocket;
import org.apache.httpcore.*;
import org.apache.httpcore.config.MessageConstraints;
import org.apache.httpcore.entity.ByteArrayEntity;
import org.apache.httpcore.impl.DefaultBHttpServerConnection;
import org.apache.httpcore.message.BasicHttpResponse;

/** Android-compatible transport using AndServer's relocated HttpCore (no Android framework dependency). */
public final class LanHttpServer implements Closeable {
    private final Routes routes;
    private final ServerSocket listener;
    private final String scheme;
    private final int idleMs;
    private final long requestDeadlineMs;
    private final ThreadPoolExecutor workers;
    private final ThreadPoolExecutor streamWorkers = new ThreadPoolExecutor(
            0, 8, 30L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>());
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
    private final Set<Socket> clients = Collections.newSetFromMap(new ConcurrentHashMap<Socket,Boolean>());

    /** Construction binds and starts. Supply an exact management interface address, not 0.0.0.0. */
    public LanHttpServer(Routes routes, InetAddress address, int port, int workers,
                         int idleMs, long requestDeadlineMs, ServerSocketFactory factory) throws IOException {
        if(address==null || address.isMulticastAddress()
                || workers<2 || workers>32 || idleMs<1000 || requestDeadlineMs<idleMs)
            throw new IllegalArgumentException("Explicit bind address and bounded connection limits required");
        this.routes=Objects.requireNonNull(routes);
        if(routes.requiresFactoryLoopback() && !"127.0.0.1".equals(address.getHostAddress()))
            throw new IllegalArgumentException("Factory account listener must bind exactly to 127.0.0.1.");
        this.idleMs=idleMs; this.requestDeadlineMs=requestDeadlineMs;
        this.workers=new ThreadPoolExecutor(workers,workers,0,TimeUnit.MILLISECONDS,new SynchronousQueue<Runnable>());
        deadlines.setRemoveOnCancelPolicy(true);
        listener=Objects.requireNonNull(factory).createServerSocket();
        scheme=listener instanceof SSLServerSocket ? "https" : "http";
        if(!routes.supportsScheme(scheme)) {
            close();
            throw new IllegalArgumentException("Password login requires a configured HTTPS server socket except for an explicit test fixture.");
        }
        try { listener.bind(new InetSocketAddress(address,port),workers*2); }
        catch(IOException e) { close(); throw e; }
        Thread acceptor=new Thread(this::accept,"AMP-http-listener");
        acceptor.setDaemon(true); acceptor.start();
    }

    public int localPort(){return listener.getLocalPort();}

    private void accept(){
        while(!listener.isClosed()) {
            Socket socket=null;
            try {
                socket=listener.accept(); socket.setSoTimeout(idleMs); clients.add(socket);
                if(listener.isClosed()) { forget(socket); break; }
                final Socket accepted=socket;
                workers.execute(() -> serve(accepted));
            } catch(RejectedExecutionException | IOException e) {
                if (socket!=null) forget(socket);
                else { close(); break; }
            }
        }
    }

    private void serve(Socket socket){
        ScheduledFuture<?> timeout=null;
        boolean handedOff=false;
        try {
            timeout=deadlines.schedule(() -> forget(socket),requestDeadlineMs,TimeUnit.MILLISECONDS);
            DefaultBHttpServerConnection connection=new DefaultBHttpServerConnection(8192,null,null,
                    MessageConstraints.custom().setMaxLineLength(4096).setMaxHeaderCount(48).build());
            connection.bind(socket);
            HttpRequest raw;
            try { raw=connection.receiveRequestHeader(); }
            catch(org.apache.httpcore.ProtocolException e){ write(connection,bad(400,"invalid_headers"),false); return; }
            String method=raw.getRequestLine().getMethod();
            String target=raw.getRequestLine().getUri();
            if(!target.startsWith("/") || target.startsWith("//") || target.contains("#") || !method.matches("[A-Z]{1,10}")){
                write(connection,bad(400,"invalid_target"),false); return;
            }
            Map<String,String> headers=new HashMap<>();
            for(Header h:raw.getAllHeaders()) {
                String name=h.getName().toLowerCase(Locale.ROOT);
                if(headers.put(name,h.getValue())!=null &&
                        Arrays.asList("host","content-length","transfer-encoding","origin","authorization","cookie",
                                      "content-type","x-filename","if-match","expect","sec-fetch-site").contains(name)){
                    write(connection,bad(400,"duplicate_header"),"HEAD".equals(method)); return;
                }
            }
            if(headers.containsKey("transfer-encoding")){
                write(connection,bad(headers.containsKey("content-length")?400:411,"invalid_framing"),"HEAD".equals(method)); return;
            }
            if(headers.containsKey("expect")){
                write(connection,bad(417,"expectation_not_supported"),"HEAD".equals(method)); return;
            }
            long length=0;
            String len=headers.get("content-length");
            if(len!=null){
                if(!len.matches("[0-9]{1,19}")) { write(connection,bad(400,"invalid_length"),false); return; }
                try{length=Long.parseLong(len);}catch(NumberFormatException e){write(connection,bad(400,"invalid_length"),false);return;}
            }
            if(length>0 && !(raw instanceof HttpEntityEnclosingRequest)){
                write(connection,bad(400,"unexpected_body"),"HEAD".equals(method)); return;
            }
            InputStream body=new ByteArrayInputStream(new byte[0]);
            if(length>0) {
                HttpEntityEnclosingRequest request=(HttpEntityEnclosingRequest)raw;
                connection.receiveRequestEntity(request);
                HttpEntity entity=request.getEntity();
                if(entity.getContentLength()!=length){write(connection,bad(400,"invalid_framing"),false);return;}
                body=entity.getContent();
            }
            int q=target.indexOf('?');
            String path=q<0 ? target : target.substring(0,q);
            String query=q<0 ? null : target.substring(q+1);
            Routes.Response response=routes.handle(new Routes.Request(method,path,query,
                    socket.getInetAddress().getHostAddress(),scheme,headers,len==null ? -1 : length,body));
            if (response.stream != null && !"HEAD".equals(method)) {
                if (timeout!=null) { timeout.cancel(false); timeout=null; }
                try {
                    final Socket streamSocket=socket;
                    final Routes.Response streamResponse=response;
                    streamWorkers.execute(() -> serveStream(streamSocket, streamResponse));
                    handedOff=true; // Ownership transferred to streamWorkers.
                    return;
                } catch (RejectedExecutionException busy) {
                    write(connection,bad(503,"preview_busy"),false);
                    return;
                }
            }
            // One request per connection: never drain an unauthorized or rejected upload.
            write(connection,response,"HEAD".equals(method));
        } catch(IOException | HttpException | RejectedExecutionException ignored){
            // Cloud/box disconnects and slow headers are connection-local, not listener failures.
        } finally {
            if (timeout!=null) timeout.cancel(false);
            if (!handedOff) forget(socket);
        }
    }

    private void serveStream(Socket socket, Routes.Response result) {
        try {
            socket.setSoTimeout(15_000);
            socket.setTcpNoDelay(true);
            OutputStream out=new BufferedOutputStream(socket.getOutputStream(), 16384);
            StringBuilder head=new StringBuilder("HTTP/1.1 ")
                    .append(result.status).append(' ').append(reason(result.status)).append("\r\n");
            for (Map.Entry<String,String> h:result.headers.entrySet()) {
                head.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
            }
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            result.stream.write(out);
        } catch (IOException ignored) {
            // Client closed preview tab/image or network dropped.
        } finally {
            forget(socket);
        }
    }

    private static Routes.Response bad(int status,String code){
        byte[] body=("{\"error\":{\"code\":\""+code+"\",\"message\":\"Invalid HTTP request.\"}}").getBytes(StandardCharsets.UTF_8);
        return new Routes.Response(status,"application/json; charset=utf-8",body);
    }
    private static void write(DefaultBHttpServerConnection c,Routes.Response result,boolean head) throws IOException,HttpException{
        HttpResponse response=new BasicHttpResponse(HttpVersion.HTTP_1_1,result.status,reason(result.status));
        for(Map.Entry<String,String> h:result.headers.entrySet()) response.setHeader(h.getKey(),h.getValue());
        response.setHeader("Connection","close");
        if(result.status!=204) response.setHeader("Content-Length",Integer.toString(result.body.length));
        if(!head && result.status!=204) response.setEntity(new ByteArrayEntity(result.body));
        c.sendResponseHeader(response);
        if(!head && result.status!=204 && result.body.length>0) c.sendResponseEntity(response);
        c.flush();
    }
    private static String reason(int n){
        switch(n){
            case 200:return "OK"; case 201:return "Created"; case 202:return "Accepted"; case 204:return "No Content"; case 206:return "Partial Content";
            case 400:return "Bad Request"; case 401:return "Unauthorized"; case 403:return "Forbidden"; case 404:return "Not Found";
            case 405:return "Method Not Allowed"; case 408:return "Request Timeout"; case 411:return "Length Required";
            case 412:return "Precondition Failed"; case 413:return "Content Too Large"; case 415:return "Unsupported Media Type";
            case 416:return "Range Not Satisfiable";
            case 417:return "Expectation Failed"; case 422:return "Unprocessable Content"; case 428:return "Precondition Required";
            case 429:return "Too Many Requests"; case 503:return "Service Unavailable"; case 507:return "Insufficient Storage";
            default:return "Error";
        }
    }
    private void forget(Socket s){clients.remove(s);try{s.close();}catch(IOException ignored){}}
    @Override public void close(){
        try{listener.close();}catch(IOException ignored){}
        for(Socket socket:clients) forget(socket);
        workers.shutdownNow(); streamWorkers.shutdownNow(); deadlines.shutdownNow();
    }
}


param(
    [int]$Port = 8080
)

javac -d out src/main/java/com/example/webchat/WebChatServer.java
java -cp out com.example.webchat.WebChatServer $Port

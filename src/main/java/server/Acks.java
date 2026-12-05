package server;

/** Builds ACK messages. Kept separate from Protocol, which only encodes and decodes. */
public class Acks {

    // Builds the ACK for a message the store just saved (or recognized as a duplicate).
    public static Message makeAck(Message stored) {
        Message ack = new Message();
        ack.type = Message.Type.ACK;
        ack.clientMsgId = stored.clientMsgId;  // lets the client match this ACK to what it sent
        ack.id = stored.id;                    // the permanent server-assigned number
        ack.target = stored.sender;            // the ACK goes back to the sender only
        ack.sender = "server";
        ack.timestamp = System.currentTimeMillis();
        return ack;
    }
}
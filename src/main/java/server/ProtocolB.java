package server;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;

public class ProtocolB implements Protocol {
    private final Gson gson = new Gson();

    @Override
    public String encode(Message m) {
        if (m == null) {
            throw new IllegalArgumentException("Cannot encode null Message");
        }
        return gson.toJson(m);
    }

    @Override
    public Message decode(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return createErrorMessage("Empty JSON payload received");
        }
        try {
            Message msg = gson.fromJson(raw, Message.class);
            if (msg == null || msg.type == null) {
                return createErrorMessage("Malformed JSON: missing or invalid message type");
            }
            return msg;
        } catch (JsonSyntaxException e) {
            return createErrorMessage("Invalid JSON syntax: " + e.getMessage());
        }
    }

    private Message createErrorMessage(String reason) {
        Message err = new Message();
        err.type = Message.Type.ERROR;
        err.sender = "SERVER";
        err.text = reason;
        err.timestamp = System.currentTimeMillis();
        return err;
    }
}

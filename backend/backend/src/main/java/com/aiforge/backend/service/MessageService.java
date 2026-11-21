package com.aiforge.backend.service;

import com.aiforge.backend.dto.MessageResponse;
import com.aiforge.backend.entity.Message;
import com.aiforge.backend.repository.MessageRepository;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class MessageService {

    private final MessageRepository messageRepository;


    public MessageService(MessageRepository messageRepository) {
        this.messageRepository = messageRepository;
    }


    // Get all messages of a conversation
    public List<MessageResponse> getConversationMessages(Long conversationId) {

        List<Message> messages =
                messageRepository
                        .findByConversationIdOrderByCreatedAtAsc(conversationId);


        return messages.stream()
                .map(message -> new MessageResponse(
                        message.getId(),
                        message.getRole(),
                        message.getContent(),
                        message.getCreatedAt()
                ))
                .toList();
    }

}
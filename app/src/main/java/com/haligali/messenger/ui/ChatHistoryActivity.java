package com.haligali.messenger.ui;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;

import java.util.ArrayList;
import java.util.List;

public class ChatHistoryActivity extends AppCompatActivity {
    
    private RecyclerView list;
    private TextView tabAll, tabPhotos, tabDocs;
    private List<Msg> allMessages;
    
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_chat_history);
        
        initViews();
        setupListeners();
        loadChatHistory();
    }
    
    private void initViews() {
        list = findViewById(R.id.list);
        tabAll = findViewById(R.id.tab_all);
        tabPhotos = findViewById(R.id.tab_photos);
        tabDocs = findViewById(R.id.tab_docs);
        
        // Setup RecyclerView
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(new ChatHistoryAdapter()); // Need to implement!
    }
    
    private void setupListeners() {
        findViewById(R.id.back).setOnClickListener(v -> finish());
        
        tabAll.setOnClickListener(v -> {
            // Показать все сообщения  
            updateTabSelection(tabAll);
        });
        
        tabPhotos.setOnClickListener(v -> {
            // Показать фото
            updateTabSelection(tabPhotos);
        });
        
        tabDocs.setOnClickListener(v -> {
            // Показать документы
            updateTabSelection(tabDocs);
        });
    }
    
    private void updateTabSelection(TextView selectedTab) {
        // Сбросить все выделения
        tabAll.setTextColor(getResources().getColor(R.color.chats_text_secondary));
        tabPhotos.setTextColor(getResources().getColor(R.color.chats_text_secondary));
        tabDocs.setTextColor(getResources().getColor(R.color.chats_text_secondary));
        
        // Выделить выбранный
        selectedTab.setTextColor(getResources().getColor(R.color.chats_accent));
    }
    
    private void loadChatHistory() {
        // Получить все сообщения (или ограничить по типам)
        allMessages = new ArrayList<>();
        
        // TODO: Загрузка конкретных сообщений в порядке хронологии
        // Использовать ChatStore.messagesFor() для получения сообщений
    }
}
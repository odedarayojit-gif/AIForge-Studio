import Sidebar from "../components/Sidebar";
import ChatBox from "../components/ChatBox";
import { useState } from "react";

function Dashboard() {

    const [selectedDocuments, setSelectedDocuments] =
        useState([]);


    const handleNewChat = () => {

        window.dispatchEvent(
            new Event("aiforge-new-chat")
        );

    };


    return (

        <div
          style={{
    position: "fixed",
    inset: 0,
    display: "flex",
    width: "100vw",
    height: "100vh",
    margin: 0,
    padding: 0,
    overflow: "hidden"
}}
        >

            <Sidebar
                handleNewChat={handleNewChat}
            />

            


           <main
    style={{
        flex: 1,
        minWidth: 0,
        height: "100vh",
        overflow: "hidden",
        borderLeft: "1px solid #e5e7eb",
        background: "#ffffff"
    }}
>

              <ChatBox
    selectedDocuments={
        selectedDocuments
    }
    setSelectedDocuments={
        setSelectedDocuments
    }
/>

            </main>

        </div>

    );

}


export default Dashboard;